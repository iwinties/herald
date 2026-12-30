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
    private static final int CARD_ENTER_MS = 280, CARD_MOVE_MS = 260, CARD_LEAVE_MS = 180, CARD_RESIZE_MS = 300;
    private static final android.view.animation.Interpolator CARD_IN =
            new android.view.animation.PathInterpolator(0.22f, 1f, 0.36f, 1f);
    private static final android.view.animation.Interpolator CARD_OUT =
            new android.view.animation.PathInterpolator(0.4f, 0f, 1f, 1f);
    private static final android.view.animation.Interpolator CARD_RESIZE =
            new android.view.animation.PathInterpolator(0.4f, 0f, 0.2f, 1f);
    private final HeraldService service;
    private final Settings settings;
    private final ImageStore images;
    private final ChipBoard chips;
    final CardBoard cards;
    private final WindowManager wm;
    private final AmbientDisplay ambient;
    private final EdgeGlowOverlay edgeGlow;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(3, 3, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64));
    private final File spool;
    private volatile boolean closed;
    private volatile long privacyVersion;
    /** How many web pages may be live at once. The API reads it too. */
    private volatile int webPages;
    private boolean webPagesClosing;
    private long paintedPrivacy;
    private final java.util.Set<HttpURLConnection> downloads = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Map<String, Window> windows = new HashMap<>();
    private final Map<String, Window> retiring = new HashMap<>();
    private final Map<CardSpec, File> stills = new HashMap<>();
    private final Map<String, ChipBar> bars = new HashMap<>();
    private final Map<String, ChipBar> retiringBars = new HashMap<>();
    private final ChipPulse pulses = new ChipPulse();
    private long chipRevision = -1;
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
    /** The chip focused last in each row or panel of the open HUD, by position. */
    private final Map<String,String> lastFocus = new HashMap<>();
    /** The chip focused last while the HUD has been open, in any row. */
    private String lastChip;
    private ChipSpec armedChip;
    private Map<String,Object> armedLocal;
    private View chipOwner;
    private ChipTooltip tooltip;
    private Map<String,Object> tipRow;
    private String tipChipId, tipMeterStyle, tipStepHint, tipStepArrows, tipAltArrows, tipConfirmChipId, tipConfirmSig, optimisticChipId, adjustingChipId;
    private Map<String,Object> tipStyleSig;
    private int tipFontChanges;
    private boolean tipVertical, tipHasMeter, tipAdjusting, tipShowOk = true, hudWasOpen, wasWatching;
    private int lastHudIdleSec;
    private long tipSettledAt, confirmUntil, optimisticUntil;
    private double optimisticValue = Double.NaN;
    private final Runnable refreshTip = this::render;
    private final Runnable clearConfirm = () -> {
        tipConfirmChipId = null;
        tipConfirmSig = null;
        confirmUntil = 0;
        if (tooltip != null) tooltip.setConfirming(false, null);
        changed();
    };
    private final Runnable longPressAdjust = () -> {
        if (armedChip != null && selectedChip != null && armedChip.id.equals(selectedChip.get("id"))) {
            String id = armedChip.id;
            armedChip = null;
            resetConfirm();
            adjustingChipId = id;
            for (ChipBar bar : bars.values()) bar.animatePress(id);
            changed();
        }
    };
    private final Runnable optimisticExpire = () -> {
        if (optimisticChipId != null && SystemClock.uptimeMillis() >= optimisticUntil) {
            String expiredId = optimisticChipId;
            optimisticChipId = null;
            optimisticUntil = 0;
            optimisticValue = Double.NaN;
            tipRow = null;
            for (ChipBar bar : bars.values()) bar.restoreOptimisticMeter(expiredId);
            changed();
        }
    };
    private final Runnable hudIdleClose = this::closeHudIfIdle;
    private final Map<String,Integer> chipOffsets = new HashMap<>();
    private final Map<String,Runnable> optimisticToggleTimers = new HashMap<>();

    private void triggerOptimisticToggle(ChipSpec press) {
        if (press == null || press.button == null || !"toggle".equals(press.button.get("id"))) return;
        if (!"on".equals(press.state) && !"off".equals(press.state)) return;
        Boolean currentOpt = null;
        for (ChipBar bar : bars.values()) {
            Boolean v = bar.optimisticToggleOn(press.id);
            if (v != null) { currentOpt = v; break; }
        }
        boolean nextOn = currentOpt != null ? !currentOpt : !"on".equals(press.state);
        for (ChipBar bar : bars.values()) bar.setOptimisticToggle(press.id, nextOn);
        if (tooltip != null && press.id.equals(tipChipId) && press.button.get("label") instanceof String) {
            String curLabel = (String) press.button.get("label");
            String flipped = nextOn && curLabel.startsWith("Turn on ")
                    ? "Turn off " + curLabel.substring(8)
                    : (!nextOn && curLabel.startsWith("Turn off ") ? "Turn on " + curLabel.substring(9) : curLabel);
            if (!flipped.equals(curLabel)) {
                tooltip.updateInPlace(flipped, null, null, false);
            }
        }
        Runnable old = optimisticToggleTimers.remove(press.id);
        if (old != null) main.removeCallbacks(old);
        final String cid = press.id;
        Runnable revert = () -> {
            optimisticToggleTimers.remove(cid);
            for (ChipBar bar : bars.values()) bar.restoreOptimisticToggle(cid);
        };
        optimisticToggleTimers.put(cid, revert);
        main.postDelayed(revert, 2500);
    }

    private void cancelOptimisticToggleTimers() {
        for (Runnable r : optimisticToggleTimers.values()) main.removeCallbacks(r);
        optimisticToggleTimers.clear();
    }

    /** Watching a camera is not idling: one that has the remote or fills the screen holds the HUD open. */
    private boolean watchingCamera() {
        String camera = cards.hudCamera();
        for (Window w : windows.values())
            if (w.isMonitor && w.view != null && (w.view.coversStatus() || w.view.spec.id.equals(camera))) return true;
        return false;
    }

    private void closeHudIfIdle() {
        if (!closed && cards.hudOpen() && !watchingCamera()) cards.setHud(false);
    }

    private void bumpHudIdleTimer() {
        main.removeCallbacks(hudIdleClose);
        if (closed || !cards.hudOpen() || watchingCamera()) return;
        Object raw = settings.hudDisplay().get("hud_idle_timeout");
        int secs = raw instanceof Number ? ((Number) raw).intValue() : 0;
        if (secs > 0) main.postDelayed(hudIdleClose, secs * 1000L);
    }

    private void clearOptimistic() {
        main.removeCallbacks(optimisticExpire);
        if (optimisticChipId != null) {
            for (ChipBar bar : bars.values()) bar.restoreOptimisticMeter(optimisticChipId);
        }
        optimisticChipId = null;
        optimisticUntil = 0;
        optimisticValue = Double.NaN;
    }

    private void resetConfirm() {
        boolean was = tipConfirmChipId != null;
        main.removeCallbacks(clearConfirm);
        tipConfirmChipId = null;
        tipConfirmSig = null;
        confirmUntil = 0;
        if (tooltip != null) tooltip.setConfirming(false, null);
        if (was && tooltip != null) changed();
    }

    private void hideTip() {
        main.removeCallbacks(refreshTip);
        remove(tooltip);
        tooltip = null;
        tipRow = null;
        tipChipId = null;
        tipStyleSig = null;
        tipStepArrows = null;
        tipAltArrows = null;
        tipAdjusting = false;
    }

    private boolean anyQuickControl() {
        for (ChipBar bar : bars.values()) if (bar.hasQuickControl()) return true;
        return ChipLayout.firstQuickControl(ChipLayout.actions(groups)) >= 0;
    }

    private boolean handleChipBack() {
        if (MonitorShortcut.passedOnBack()) return true;
        armedLocal = null;
        // A camera or card that has the remote gets Back itself.
        if (cards.hudCamera() != null) return false;
        if (cards.collapseActivity()) return true;
        main.removeCallbacks(longPressAdjust);
        armedChip = null;
        if (adjustingChipId != null) {
            adjustingChipId = null;
            changed();
            return true;
        }
        if (tipConfirmChipId != null) {
            resetConfirm();
            changed();
            return true;
        }
        if (selectedChip != null) {
            boolean camera = chipOwner instanceof Window;
            boolean directClose = !camera && ("never".equals(settings.display().get("hud_close_visibility")) || anyQuickControl());
            leaveChips();
            // The camera only holds the keys for the chip, so there is no Close HUD button to go back to.
            if (camera) cards.setHud(false);
            return !directClose;
        }
        return false;
    }

    private void leaveChips() {
        armedLocal = null;
        main.removeCallbacks(longPressAdjust);
        adjustingChipId = null;
        armedChip = null;
        armedChipKey = 0;
        resetConfirm();
        clearOptimistic();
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
        if (event.getAction() == KeyEvent.ACTION_DOWN && cards.hudOpen()) bumpHudIdleTimer();
        if (key == KeyEvent.KEYCODE_BACK || !cards.hudOpen() || service.pairingVisible()
                || coversStatus(windows.values()) || coversStatus(retiring.values())) {
            if (key == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_DOWN) {
                main.removeCallbacks(longPressAdjust);
                armedChip = null;
            }
            return false;
        }
        boolean direction = key >= KeyPolicy.UP && key <= KeyPolicy.RIGHT;
        boolean ok = key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER
                || key == KeyEvent.KEYCODE_NUMPAD_ENTER;
        if (!direction && !ok) return false;
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        List<Map<String,Object>> actions = ChipLayout.actions(groups);
        if (selectedChip == null) {
            if (!entry || !direction || !down || event.getRepeatCount() != 0) return false;
            HudNav.Target from = owner instanceof Window ? cameraTarget((Window)owner) : viewTarget(owner);
            HudNav.Target to = nextTarget(from, key, null);
            if (to == null) return false;
            Window camera = cameraWindow(to);
            if (camera != null) return hopToMonitor(camera, key);
            selectedIndex = indexOf(actions, to.id);
            if (owner instanceof HudClose) ((HudClose)owner).chipSelected(true);
            else cards.leaveCamera();
            chipOwner = owner;
        } else {
            if (chipOwner != owner || actions.isEmpty()) { leaveChips(); return true; }
            ChipBar currentBar = bars.get(ChipLayout.positionOf(groups, selectedChip));
            boolean inGrid = currentBar != null && currentBar.isGrid();
            boolean vertical = currentBar != null && currentBar.isVertical();
            Map<?, ?> btn = (Map<?, ?>) selectedChip.get("button");
            boolean steppable = btn != null && Boolean.TRUE.equals(btn.get("step"));
            boolean hasAlt = btn != null && Boolean.TRUE.equals(btn.get("alt"));
            boolean adjustOnOk = (steppable || hasAlt) && "adjust".equals(btn.get("id"));
            // A grid always needs a held chip to step. Elsewhere only a second pair of arrows needs the focus to stay put.
            boolean holdToAdjust = inGrid && steppable || hasAlt;
            if (ok && String.valueOf(selectedChip.get("id")).startsWith("@")) {
                if (down && event.getRepeatCount() == 0) {
                    armedLocal = selectedChip;
                    armedChipKey = key;
                    armedChip = null;
                } else if (event.getAction() == KeyEvent.ACTION_UP) {
                    Map<String,Object> local = armedLocal;
                    armedLocal = null;
                    if (!event.isCanceled() && armedChipKey == key && selectedChip.equals(local)
                            && event.getEventTime()-event.getDownTime() < android.view.ViewConfiguration.getLongPressTimeout()) {
                        cards.localAction((String)local.get("id"));
                        changed();
                    }
                }
                return true;
            }
            if (ok) {
                if (down) {
                    armedLocal = null;
                    if (event.getRepeatCount() == 0) {
                        if (adjustingChipId != null) {
                            main.removeCallbacks(longPressAdjust);
                            adjustingChipId = null;
                            armedChip = null;
                            changed();
                            return true;
                        }
                        armedChip = chips.capture(selectedChip);
                        armedChipKey = key;
                        if (holdToAdjust && armedChip != null) {
                            main.removeCallbacks(longPressAdjust);
                            main.postDelayed(longPressAdjust, 380);
                        }
                    }
                } else if (event.getAction() == KeyEvent.ACTION_UP) {
                    main.removeCallbacks(longPressAdjust);
                    ChipSpec press = armedChip;
                    armedChip = null;
                    if (!event.isCanceled() && armedChipKey == key && press != null
                            && event.getEventTime()-event.getDownTime() < android.view.ViewConfiguration.getLongPressTimeout()) {
                        if (adjustOnOk) {
                            resetConfirm();
                            if (holdToAdjust) adjustingChipId = press.id;
                            for (ChipBar bar : bars.values()) bar.animatePress(press.id);
                            changed();
                            return true;
                        }
                        boolean needsConfirm = press.button != null && Boolean.TRUE.equals(press.button.get("confirm"));
                        long now = SystemClock.uptimeMillis();
                        String pressConfirmSig = ChipLayout.confirmKey(press.id, press.button, press.occurrence);
                        if (needsConfirm && (!press.id.equals(tipConfirmChipId)
                                || !pressConfirmSig.equals(tipConfirmSig) || now >= confirmUntil)) {
                            tipConfirmChipId = press.id;
                            tipConfirmSig = pressConfirmSig;
                            confirmUntil = now + 3500;
                            main.removeCallbacks(clearConfirm);
                            main.postDelayed(clearConfirm, 3500);
                            String prompt = press.button.get("confirm_label") instanceof String
                                    ? (String) press.button.get("confirm_label")
                                    : service.getString(R.string.confirm_again, press.button.get("label"));
                            if (tooltip != null) tooltip.setConfirming(true, prompt);
                            for (ChipBar bar : bars.values()) bar.animatePress(press.id);
                            changed();
                            return true;
                        }
                        resetConfirm();
                        try {
                            if (chips.press(press, service.events())) {
                                for (ChipBar bar : bars.values()) bar.animatePress(press.id);
                                triggerOptimisticToggle(press);
                            }
                        } catch (Api.Failure failure) {
                            android.widget.Toast.makeText(service, "Couldn’t save this chip action.", android.widget.Toast.LENGTH_SHORT).show();
                        }
                        changed();
                    }
                }
                return true;
            }
            if (!down) return true;
            main.removeCallbacks(longPressAdjust);
            armedChip = null;
            boolean adjusting = holdToAdjust && adjustingChipId != null && adjustingChipId.equals(selectedChip.get("id"));
            String arrow = ChipLayout.arrow(key, inGrid, vertical, steppable, hasAlt, adjusting);
            if (arrow != null && arrow.startsWith("alt_")) {
                // One action per press: a held arrow must not skip through tracks or HVAC modes.
                if (event.getRepeatCount() == 0) {
                    resetConfirm();
                    ChipSpec target = chips.capture(selectedChip);
                    if (target != null && chips.alt(target, arrow.equals("alt_up"), service.events()) && currentBar != null)
                        currentBar.animatePress(target.id);
                }
                return true;
            }
            if (arrow != null) {
                if (event.getRepeatCount() % 3 == 0) {
                    resetConfirm();
                    boolean up = arrow.equals("step_up");
                    ChipSpec target = chips.capture(selectedChip);
                    if (target != null && chips.step(target, up, service.events())) {
                        if (currentBar != null) currentBar.animatePress(target.id);
                        if (target.meter != null) {
                            long now = SystemClock.uptimeMillis();
                            double baseVal = target.id.equals(optimisticChipId) && now < optimisticUntil && !Double.isNaN(optimisticValue)
                                    ? optimisticValue
                                    : (target.meter.get("value") instanceof Number ? ((Number) target.meter.get("value")).doubleValue() : 0d);
                            double nextVal = ChipSpec.stepMeterValue(target.meter, baseVal, up);
                            String unit = target.meter.get("unit") instanceof String ? (String) target.meter.get("unit") : "";
                            optimisticChipId = target.id;
                            optimisticValue = nextVal;
                            optimisticUntil = now + 1800;
                            main.removeCallbacks(optimisticExpire);
                            main.postDelayed(optimisticExpire, 1800);
                            if (tooltip != null && target.id.equals(tipChipId)) tooltip.animateMeterValue(nextVal, unit);
                            if (currentBar != null) {
                                currentBar.setOptimisticMeter(target.id, ChipSpec.meterFraction(target.meter, nextVal),
                                        ChipSpec.formatMeterValue(nextVal, unit));
                            }
                        }
                    }
                }
                return true;
            }
            boolean lockedOnHudClose = chipOwner instanceof HudClose
                    && ("never".equals(settings.display().get("hud_close_visibility")) || anyQuickControl());
            int index = ChipLayout.survivor(actions,selectedChip,selectedIndex), moved = index;
            String id = (String)actions.get(index).get("id"), position = ChipLayout.positionOf(groups, actions.get(index));
            ChipLayout.Group group = groups.get(position);
            String layoutMode = currentBar == null ? "row" : currentBar.layoutMode();
            boolean ownSteps = currentBar != null && LookMotif.resolveNav(layoutMode, currentBar.panelStyle()).optedIn;
            // A Look panel with its own steps uses them first. Everything else goes by place on the screen.
            if (ownSteps) moved = ChipLayout.moveWithNav(groups, actions, index, key, layoutMode, currentBar.panelStyle());
            boolean turnsPage = moved != index && !group.visible.contains(actions.get(moved));
            if (moved == index || turnsPage) {
                HudNav.Target from = chipTarget(position, id);
                HudNav.Target to = nextTarget(from, key, ownSteps ? position : null);
                Window camera = cameraWindow(to);
                if (!ownSteps && (to == null || !to.group.equals(position))) {
                    int hidden = ChipLayout.hiddenNeighbor(group, id, key, vertical,
                            "grid".equals(layoutMode) ? ChipLayout.gridColumns(position, group) : 1);
                    if (hidden >= 0) moved = actions.indexOf(group.all.get(hidden));
                }
                if (moved == index || turnsPage && camera != null) {
                    if (camera != null) { hopToMonitor(camera, key); return true; }
                    if (to == null) {
                        // A visible Close HUD hint takes focus back when nothing is above.
                        if (key == KeyPolicy.UP && chipOwner instanceof HudClose && !lockedOnHudClose) leaveChips();
                        return true;
                    }
                    moved = indexOf(actions, to.id);
                }
            }
            selectedIndex = moved;
        }
        Map<String,Object> next = actions.get(selectedIndex);
        if (next == selectedChip) return true;
        selectedChip = next;
        adjustingChipId = null;
        resetConfirm();
        clearOptimistic();
        hideTip();
        String entered = ChipLayout.positionOf(groups,next);
        lastFocus.put(entered, lastChip = (String)next.get("id"));
        if (!groups.get(entered).visible.contains(next)) chipRevision = -1;
        changed();
        return true;
    }

    private static int indexOf(List<Map<String,Object>> rows, String id) {
        for (int i = 0; i < rows.size(); i++) if (id.equals(rows.get(i).get("id"))) return i;
        return -1;
    }

    /** Where an arrow leads from {@code from}, without the chips in {@code skip}; null when nothing lies that way. */
    private HudNav.Target nextTarget(HudNav.Target from, int key, String skip) {
        if (from == null) return null;
        List<HudNav.Target> targets = new ArrayList<>();
        for (Map<String,Object> row : ChipLayout.actions(groups)) {
            String position = ChipLayout.positionOf(groups, row);
            if (position.equals(skip) || !groups.get(position).visible.contains(row)) continue;
            HudNav.Target chip = chipTarget(position, (String)row.get("id"));
            if (chip != null) targets.add(chip);
        }
        for (Window w : windows.values()) {
            if (w.view == null || !w.isShown() || w.view.coversStatus() || !cards.canFocusMonitor(w.view.spec.id)) continue;
            targets.add(cameraTarget(w));
        }
        return HudNav.move(targets, chipSize.y, from, key, lastFocus);
    }

    private HudNav.Target chipTarget(String position, String id) {
        ChipBar bar = position == null ? null : bars.get(position);
        android.graphics.Rect at = bar == null ? null : bar.faceBounds(id);
        return at == null ? null : new HudNav.Target(id, position, at.left, at.top, at.width(), at.height());
    }

    private static HudNav.Target viewTarget(View view) {
        int[] at = new int[2];
        view.getLocationOnScreen(at);
        return new HudNav.Target("", "", at[0], at[1], view.getWidth(), view.getHeight());
    }

    // '@camera' cannot be a chip id, and each camera is its own group.
    private static HudNav.Target cameraTarget(Window w) {
        CardMotion.Frame f = w.presented;
        String id = "@camera." + w.view.spec.id;
        if (f != null && f.width > 0 && f.height > 0)
            return new HudNav.Target(id, id, Math.round(f.x), Math.round(f.y), Math.round(f.width), Math.round(f.height));
        HudNav.Target at = viewTarget(w);
        return new HudNav.Target(id, id, at.x, at.y, at.width, at.height);
    }

    private Window cameraWindow(HudNav.Target target) {
        return target == null || !target.id.startsWith("@camera.") ? null : windows.get(target.id.substring(8));
    }

    private boolean hopToMonitor(Window mon, int key) {
        if (mon == null || mon.view == null) return false;
        try { cards.focusMonitor(mon.view.spec.id, true); }
        catch (Api.Failure unavailable) { return false; }
        if (key == KeyPolicy.LEFT || key == KeyPolicy.RIGHT) mon.view.selectEdge(key);
        leaveChips();
        return true;
    }

    private Map<?, ?> resolveDisplayMeter(String chipId, Map<?, ?> meter) {
        if (meter == null || chipId == null || !chipId.equals(optimisticChipId)
                || SystemClock.uptimeMillis() >= optimisticUntil || Double.isNaN(optimisticValue)) {
            return meter;
        }
        double serverVal = meter.get("value") instanceof Number ? ((Number) meter.get("value")).doubleValue() : 0d;
        double stepVal = meter.get("step") instanceof Number ? Math.abs(((Number) meter.get("step")).doubleValue()) : 0d;
        double tol = Math.max(0.05d, stepVal * 0.25d);
        if (Math.abs(serverVal - optimisticValue) <= tol) {
            main.removeCallbacks(optimisticExpire);
            optimisticChipId = null;
            optimisticUntil = 0;
            optimisticValue = Double.NaN;
            return meter;
        }
        Map<String, Object> merged = new java.util.LinkedHashMap<>();
        for (Map.Entry<?, ?> me : meter.entrySet()) merged.put(String.valueOf(me.getKey()), me.getValue());
        merged.put("value", optimisticValue);
        return merged;
    }

    private void syncTooltip(Point size, boolean dim) {
        if (selectedChip == null) { hideTip(); return; }
        String barPos = ChipLayout.positionOf(groups, selectedChip);
        ChipBar bar = bars.get(barPos);
        String chipId = (String) selectedChip.get("id");
        View anchor = bar == null ? null : bar.face(chipId);
        boolean settled = SystemClock.uptimeMillis() >= tipSettledAt;
        boolean keepMounted = tooltip != null && chipId != null && chipId.equals(tipChipId) && settled;
        if (anchor == null || !anchor.isShown() || !anchor.isLaidOut() || !settled) {
            if (!keepMounted) {
                hideTip();
                main.postDelayed(refreshTip, Math.max(40, tipSettledAt - SystemClock.uptimeMillis()));
                return;
            }
            // Keep the active tooltip mounted across a single-frame anchor relayout so stepping/toggling never flashes.
            Map<?, ?> meter = selectedChip.get("meter") instanceof Map ? (Map<?, ?>) selectedChip.get("meter") : null;
            Map<?, ?> btn = (Map<?, ?>) selectedChip.get("button");
            String label = btn != null && btn.get("label") instanceof String ? (String) btn.get("label") : "";
            String colorHex = selectedChip.get("color") instanceof String ? (String) selectedChip.get("color") : null;
            Map<?, ?> displayMeter = resolveDisplayMeter(chipId, meter);
            if (tipRow != selectedChip) {
                tipRow = selectedChip;
                tooltip.setAltHint(btn == null ? null : (String) btn.get("alt_hint"));
                tooltip.updateInPlace(label, displayMeter, colorHex, displayMeter == meter);
            }
            main.removeCallbacks(refreshTip);
            main.post(refreshTip);
            return;
        }
        boolean inGrid = bar.isGrid();
        boolean verticalBar = bar.isVertical();
        Map<String,Object> style = settings.chipVisual((String)selectedChip.get("look"),
                Settings.object(selectedChip.getOrDefault("style",Json.fields()),"style"));
        Map<?, ?> btn = (Map<?, ?>) selectedChip.get("button");
        String label = (String) btn.get("label");
        boolean steppable = Boolean.TRUE.equals(btn.get("step"));
        boolean hasAlt = Boolean.TRUE.equals(btn.get("alt"));
        boolean adjustOnOk = (steppable || hasAlt) && "adjust".equals(btn.get("id"));
        boolean adjusting = (inGrid && steppable || hasAlt) && chipId != null && chipId.equals(adjustingChipId);
        boolean showOk = inGrid || !adjustOnOk || hasAlt;
        String[] caps = ChipLayout.arrowCaps(inGrid, verticalBar, steppable, hasAlt, adjustOnOk, adjusting);
        String stepArrows = caps[0], altArrows = caps[1];
        String stepHint = steppable ? (String) btn.get("step_hint") : null;
        String altHint = hasAlt ? (String) btn.get("alt_hint") : null;
        Map<?, ?> meter = selectedChip.get("meter") instanceof Map ? (Map<?, ?>) selectedChip.get("meter") : null;
        boolean hasMeter = meter != null;
        String meterStyle = hasMeter && meter.get("style") instanceof String ? (String) meter.get("style") : "bar";
        String colorHex = selectedChip.get("color") instanceof String ? (String) selectedChip.get("color") : null;
        boolean sameStructure = tooltip != null && chipId != null && chipId.equals(tipChipId)
                && tooltip.dim == dim && tipVertical == verticalBar && tipHasMeter == hasMeter
                && tipAdjusting == adjusting && tipShowOk == showOk
                && java.util.Objects.equals(tipStepArrows, stepArrows)
                && java.util.Objects.equals(tipAltArrows, altArrows)
                && java.util.Objects.equals(tipMeterStyle, meterStyle)
                && java.util.Objects.equals(tipStepHint, stepHint)
                && tipFontChanges == Fonts.changes()
                && java.util.Objects.equals(tipStyleSig, style);
        Map<?, ?> displayMeter = resolveDisplayMeter(chipId, meter);
        if (!sameStructure) {
            hideTip();
            tipFontChanges = Fonts.changes();
            tooltip = new ChipTooltip(service,style,label,size.y,dim,stepArrows,stepHint,displayMeter,colorHex,showOk,altArrows,altHint);
            tipRow = selectedChip;
            tipChipId = chipId;
            tipVertical = verticalBar;
            tipHasMeter = hasMeter;
            tipAdjusting = adjusting;
            tipShowOk = showOk;
            tipStepArrows = stepArrows;
            tipAltArrows = altArrows;
            tipMeterStyle = meterStyle;
            tipStepHint = stepHint;
            tipStyleSig = style;
        } else if (tipRow != selectedChip) {
            tipRow = selectedChip;
            tooltip.setAltHint(altHint);
            tooltip.updateInPlace(label, displayMeter, colorHex, displayMeter == meter);
        }
        tooltip.setAdjusting(adjusting);
        boolean confirming = chipId != null && chipId.equals(tipConfirmChipId)
                && ChipLayout.confirmKey(selectedChip).equals(tipConfirmSig)
                && SystemClock.uptimeMillis() < confirmUntil;
        String confirmPrompt = btn.get("confirm_label") instanceof String
                ? (String) btn.get("confirm_label") : service.getString(R.string.confirm_again, label);
        tooltip.setConfirming(confirming, confirmPrompt);
        tooltip.measure(View.MeasureSpec.makeMeasureSpec(size.x,View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(size.y,View.MeasureSpec.AT_MOST));
        int[] at = new int[2];
        anchor.getLocationOnScreen(at);
        boolean useBarBounds = inGrid || bar.hasDockHeader();
        int[] barBounds = useBarBounds ? bar.contentBoundsOnScreen() : null;
        int width = tooltip.getMeasuredWidth(), height = tooltip.getMeasuredHeight();
        int x, y;
        boolean sidePlaced = false;
        if (verticalBar && barPos != null && (barPos.endsWith("left") || barPos.endsWith("right"))) {
            boolean toRight = barPos.endsWith("left");
            int edgeRight = barBounds != null ? barBounds[2] : (at[0] + anchor.getWidth());
            int edgeLeft = barBounds != null ? barBounds[0] : at[0];
            int sx = toRight ? edgeRight - tooltip.sideGap(true)
                    : edgeLeft - width + tooltip.sideGap(false);
            if (sx >= 0 && sx + width <= size.x) {
                int cy = at[1] + anchor.getHeight() / 2;
                int sy = Math.max(0, Math.min(size.y - height, cy - height / 2));
                tooltip.aimSide(cy - sy, toRight);
                x = sx;
                y = sy;
                sidePlaced = true;
            } else {
                x = 0; y = 0;
            }
        } else {
            x = 0; y = 0;
        }
        if (!sidePlaced) {
            int center = at[0]+anchor.getWidth()/2;
            x = ChipLayout.tooltipX(center,width,size.x);
            int topEdge = barBounds != null ? barBounds[1] : at[1];
            int bottomEdge = barBounds != null ? barBounds[3] : (at[1] + anchor.getHeight());
            int upper = topEdge - height + tooltip.gap(true);
            // Under a top row, also under a center row on the second line, where a bubble above would cover the corner rows.
            boolean above = barPos != null && barPos.startsWith("top")
                    ? (bottomEdge - tooltip.gap(false) + height > size.y && upper >= 0)
                    : upper >= 0;
            y = above ? upper : bottomEdge - tooltip.gap(false);
            x += centerRowMove(barPos, x, y, new int[]{at[0], at[1], anchor.getWidth(), anchor.getHeight()}, size);
            tooltip.aim(center-x,above);
        }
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

    /** How far a corner chip's bubble at x, y moves sideways to leave the center row at its edge visible. */
    private int centerRowMove(String position, int x, int y, int[] chip, Point size) {
        int side = position == null ? -1 : position.indexOf('_');
        String edge = side < 0 ? null : position.substring(0, side);
        ChipBar center = edge == null || !groups.containsKey(edge) ? null : bars.get(edge);
        int[] row = center == null || center.getParent() == null ? null
                : rowBox(edge, center, (WindowManager.LayoutParams) center.getLayoutParams(), size);
        return row == null ? 0 : HudNav.bubbleMove(tooltip.box(x, y), chip, row, size.x, size.y);
    }

    static final long HUD_CLOSE_HINT_MS = 4000;

    /** Holds the remote while the HUD is open: Back (or OK while shown) closes it. With display.hud_close_visibility
     *  "briefly" the hint fades after {@link #HUD_CLOSE_HINT_MS}; "never" keeps it hidden while holding Back/chip focus. */
    private final class HudClose extends android.widget.Button {
        private BackRegistration back;
        private String mode;
        private int fontChanges;
        private final Runnable fade = () -> animate().alpha(0f).setDuration(300);
        HudClose(String mode, Map<String, Object> style, int screenHeight) {
            super(service);
            setAllCaps(false);
            setText("Back  ·  Close HUD");
            setFocusableInTouchMode(true);
            setOnClickListener(view -> cards.setHud(false));
            applyLook(style, screenHeight);
            this.mode = mode;
            reveal();
        }

        private void applyLook(Map<String, Object> style, int h) {
            fontChanges = Fonts.changes();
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
            int textColor = android.graphics.Color.parseColor((String) style.get("text_color"));
            // Focused, the hint gets a ring in its text color at the Quick Controls focus width.
            // onCreateDrawableState drops the focused state while a chip holds the visual focus.
            android.graphics.drawable.GradientDrawable ring = new android.graphics.drawable.GradientDrawable();
            ring.setColor(fill);
            int closeRing = SurfaceStyle.focusStrokePx((String) style.getOrDefault("focus_ring", "normal"),
                    h, Math.max(3, Math.round(.0036f * h)));
            ring.setStroke(closeRing, textColor);
            ring.setCornerRadius(radius);
            android.graphics.drawable.StateListDrawable states = new android.graphics.drawable.StateListDrawable();
            states.addState(new int[]{android.R.attr.state_focused}, ring);
            states.addState(new int[0], bg);
            setBackground(states);
            setTextColor(textColor);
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
                back = new BackRegistration(findOnBackInvokedDispatcher(), () -> {
                    if (!handleChipBack()) cards.setHud(false);
                });
            if (focused) {
                boolean covers = coversStatus(windows.values()) || coversStatus(retiring.values());
                if (ChipLayout.canAutoSelect(cards.hudOpen(), service.pairingVisible(), covers,
                        selectedChip != null, true, mode, anyQuickControl())) {
                    selectStart(this);
                }
            } else {
                releaseBack();
                if (chipOwner == this) leaveChips();
            }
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
            if (event.getAction() == KeyEvent.ACTION_DOWN) bumpHudIdleTimer();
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
            if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) {
                if (!handleChipBack()) cards.setHud(false);
            }
            return true;
        }
    }

    private String hudClosePlacement() {
        List<String> rows = new ArrayList<>();
        for (Map.Entry<String, ChipBar> bar : bars.entrySet()) if (!bar.getValue().isVertical()) rows.add(bar.getKey());
        return HudNav.closeSpots(groups.keySet(), rows).get(0);
    }

    private boolean revealLookPage(String position, ChipLayout.Group group, String selectedId) {
        LookMotif.ControlsNav nav = LookMotif.resolveNav(settings.chipLayout(position),
                settings.chipVisual(group.panelLook(), group.panelOptions()));
        if (!nav.optedIn) return false;
        group.revealPage(selectedId, nav.pageSize);
        return true;
    }

    /** The chips have the remote while a camera beside them holds the window that gets its keys. */
    private void startOnControls(Window camera) {
        if (!camera.isMonitor || !camera.owner || !camera.hasWindowFocus() || !cards.hudOpen() || cards.hudCamera() != null
                || selectedChip != null || service.pairingVisible()
                || coversStatus(windows.values()) || coversStatus(retiring.values())) return;
        selectStart(camera);
        if (selectedChip != null) changed();
    }

    /** The chip the remote was on, also after a camera it visited went away, or the first Quick Control. */
    private void selectStart(View owner) {
        List<Map<String,Object>> actions = ChipLayout.actions(groups);
        selectChip(owner, ChipLayout.resume(actions, lastChip, ChipLayout.preferredAutoSelect(actions)));
    }

    private void selectChip(View owner, int index) {
        List<Map<String,Object>> actions = ChipLayout.actions(groups);
        if (index < 0) return;
        selectedIndex = index;
        selectedChip = actions.get(index);
        chipOwner = owner;
        if (owner instanceof HudClose) ((HudClose)owner).chipSelected(true);
        String pos = ChipLayout.positionOf(groups, selectedChip);
        lastFocus.put(pos, lastChip = (String)selectedChip.get("id"));
        ChipLayout.Group group = groups.get(pos);
        if (group != null) {
            int maxChips = (int) settings.hudDisplay().get("chip_max_visible");
            int stride = "grid".equals(settings.chipLayout(pos)) ? ChipLayout.gridColumns(pos, group) : 1;
            if (!revealLookPage(pos, group, (String) selectedChip.get("id")))
                group.reveal((String) selectedChip.get("id"), chipOffsets.getOrDefault(pos, 0), maxChips, stride);
            chipOffsets.put(pos, group.offset);
        }
        String selId = (String) selectedChip.get("id");
        for (ChipBar bar : bars.values()) bar.highlight(selId);
        tipSettledAt = SystemClock.uptimeMillis() + 380;
        if (chipSize.x > 0 && chipSize.y > 0) syncTooltip(chipSize, CardBoard.night(settings.display(), System.currentTimeMillis()));
        else changed();
    }

    private void syncHudClose(boolean needed, String visibility, Point size) {
        if (!needed) { remove(hudClose); hudClose = null; return; }
        String placement = hudClosePlacement();
        WindowManager.LayoutParams p = params(-2, -2, placement, size);
        p.flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;
        p.alpha = 1f;
        if (hudClose != null) {
            hudClose.mode(visibility);
            if (hudClose.fontChanges != Fonts.changes()) hudClose.applyLook(settings.chipVisual(null), size.y);
            WindowManager.LayoutParams old = (WindowManager.LayoutParams) hudClose.getLayoutParams();
            if (old != null && old.copyFrom(p) != 0) wm.updateViewLayout(hudClose, old);
            boolean covers = coversStatus(windows.values()) || coversStatus(retiring.values());
            if (ChipLayout.canAutoSelect(cards.hudOpen(), service.pairingVisible(), covers,
                    selectedChip != null, hudClose.hasWindowFocus(), visibility, anyQuickControl())) {
                selectStart(hudClose);
            }
            return;
        }
        hudClose = new HudClose(visibility, settings.chipVisual(null), size.y);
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

    private static boolean isTouchableCard(CardSpec spec) {
        return spec.video != null || spec.wall != null || !spec.buttons.isEmpty()
                || (spec.web != null && Boolean.TRUE.equals(spec.web.get("interactive")));
    }

    @android.annotation.TargetApi(33)
    private static void setTouchBounds(View view, int left, int top, int width, int height) {
        android.view.AttachedSurfaceControl surface = view.getRootSurfaceControl();
        if (surface != null) surface.setTouchableRegion(new android.graphics.Region(left,top,left+width,top+height));
    }

    private final class Window extends FrameLayout {
        final long position;
        CameraPerf.Window perf;
        boolean safe;

        CameraPerf.Tile tile(int page, int slot, int source, CardSpec spec, String mode, String diagMode) {
            if (perf == null) return null;
            String transport = spec.video.containsKey("webrtc") ? "broker" :
                    spec.video.containsKey("whep") ? "whep" : "url";
            return new CameraPerf.Tile(perf, page, slot, source, transport, mode,
                    diagMode, MediaDiagnostics.transportForVideo(spec.video));
        }

        CardView view;
        VideoCard video;
        java.util.List<WallCell> wall;
        WebRtcWall wallWeb;
        /** Wall cell stills by source position (page * max + cell) for the window's current monitor. */
        final Map<Integer, WallGrid.Still> wallStills = new java.util.HashMap<>();
        /** Token for this window's snapshot expiry callbacks, removed with the stills they reference. */
        final Object stillToken = new Object();
        MonitorPreload preload;
        int streamIndex, queuedKey;
        boolean browsing, isMonitor;
        WindowManager.LayoutParams layout, nextLayout;
        boolean loading, pictured, owner, gainedOwner;
        CardMotion.Frame nextFrame, target, presented;
        /** The area a leaving card still crosses. */
        int[] leaving;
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

        /** A card that lets touches through, so Android limits its opacity. */
        boolean passive() { return view != null && !view.edgeGlowOnly && !isTouchableCard(view.spec); }

        /** Takes effect at once, also in the middle of a motion. */
        void passiveAlpha(float alpha) {
            nextLayout.alpha = alpha;
            if (layout == null || layout.alpha == alpha || getParent() == null) return;
            layout.alpha = alpha;
            wm.updateViewLayout(this, layout);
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
            if (Build.VERSION.SDK_INT >= 33 && isTouchableCard(view.spec))
                setTouchBounds(this, left-x,top-y,width,height);

        }

        /** The layout a motion transforms from; null outside a motion (PLAN-20261201-monitor-buttons T13). */
        private CardMotion.Frame morphBase;
        /** Cover retained after a bezel-edge slide so t=1.0 and exit never resize/move the WindowManager surface. */
        private CardMotion.Frame settledCover;
        /** A camera card's expand or minimize, drawn over its compact layout by CardView.morphCamera (T14). */
        private boolean cameraMorph;
        /** True while view and decoration are cached as hardware layers for a static slide/fade. */
        private boolean morphLayers;

        private boolean canKeepCover(CardMotion.Frame frame, CardMotion.Frame cover) {
            if (frame.full > 0 || cover == frame || nextLayout == null) return false;
            int[] edge = view.insets;
            int nx0 = Math.max(0, Math.min(screenW - 1, Math.round(frame.x) - edge[0]));
            int ny0 = Math.max(0, Math.min(screenH - 1, Math.round(frame.y) - edge[1]));
            int nx1 = Math.min(screenW, Math.round(frame.x + frame.width) + edge[2]);
            int ny1 = Math.min(screenH, Math.round(frame.y + frame.height) + edge[3]);
            int cx0 = Math.max(0, Math.min(screenW - 1, Math.round(cover.x) - edge[0]));
            int cy0 = Math.max(0, Math.min(screenH - 1, Math.round(cover.y) - edge[1]));
            int cx1 = Math.min(screenW, Math.round(cover.x + cover.width) + edge[2]);
            int cy1 = Math.min(screenH, Math.round(cover.y + cover.height) + edge[3]);
            int extraW = (cx1 - cx0) - (nx1 - nx0), extraH = (cy1 - cy0) - (ny1 - ny0);
            boolean touchSafe = (nextLayout.flags & WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0
                    || Build.VERSION.SDK_INT >= 33;
            return extraW <= screenW / 8 && extraH <= screenH / 8 && (touchSafe || (extraW <= 96 && extraH <= 96));
        }

        /**
         * Starts a motion from one frame to another: the card is laid out once at its target in a window covering
         * both, and every frame after that is a transform of the drawn layers, so a TV does no layout or window
         * update per frame (each took over 100 ms with two camera pages on an onn 4K Pro).
         * Returns true when the WindowManager geometry changed (needs layout settle before animating).
         */
        boolean startMorph(CardMotion.Frame from, CardMotion.Frame to) { return startMorph(from, to, to); }

        /** As above, laid out at base (the target, or the current frame for a card that is leaving). */
        boolean startMorph(CardMotion.Frame from, CardMotion.Frame to, CardMotion.Frame base) {
            float x0 = Math.min(from.x, to.x), y0 = Math.min(from.y, to.y);
            float x1 = Math.max(from.x + from.width, to.x + to.width), y1 = Math.max(from.y + from.height, to.y + to.height);
            if (settledCover != null && base.full == 0 && from.full == 0 && to.full == 0) {
                x0 = Math.min(x0, settledCover.x);
                y0 = Math.min(y0, settledCover.y);
                x1 = Math.max(x1, settledCover.x + settledCover.width);
                y1 = Math.max(y1, settledCover.y + settledCover.height);
            }
            int prevX = layout != null ? layout.x : Integer.MIN_VALUE;
            int prevY = layout != null ? layout.y : Integer.MIN_VALUE;
            int prevW = layout != null ? layout.width : -1;
            int prevH = layout != null ? layout.height : -1;
            resizeSurface = false;
            endMorph();
            CardMotion.Frame cover = new CardMotion.Frame(x0, y0, x1 - x0, y1 - y0, base.opacity, base.full);
            drawFrame(base, cover);
            if (base == to) settledCover = canKeepCover(to, cover) ? cover : null;
            else if (base.full > 0 || from.full != to.full) settledCover = null;
            morphBase = base;
            cameraMorph = view.cameraCard && base.full == 0 && from.full != to.full;
            if (!cameraMorph && view.spec.web == null && (arriving || (video == null && wall == null))) {
                view.setLayerType(View.LAYER_TYPE_HARDWARE, null);
                view.decoration.setLayerType(View.LAYER_TYPE_HARDWARE, null);
                morphLayers = true;
            }
            morph(from);
            return layout == null || layout.x != prevX || layout.y != prevY
                    || layout.width != prevW || layout.height != prevH;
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
            // Apply opacity to the hardware-layered children rather than Window so Android skips a full-window FBO.
            view.setAlpha(current.opacity);
            view.decoration.setAlpha(current.opacity);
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
                    // Wait one extra vsync after first draw so RenderThread uploads the shadow/layer before t=0.
                    if (pendingStart == once[0]) postOnAnimation(() -> {
                        if (pendingStart == once[0]) postOnAnimation(once[0]);
                    });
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
            view.setAlpha(1f);
            view.decoration.setAlpha(1f);
            if (morphLayers) {
                morphLayers = false;
                view.setLayerType(View.LAYER_TYPE_NONE, null);
                view.decoration.setLayerType(View.LAYER_TYPE_NONE, null);
            }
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
            }, () -> {
                view.attentionGlow(0);
                endMorph();
                if (settledCover != null) presented = rest;
                else drawFrame(rest);
            });
        }

        void present(CardMotion.Frame next, boolean fresh) {
            if (safe) {
                // A long transition between opposite corners could cross a reserved zone.
                cancelMotion();
                resizeSurface = false;
                settledCover = null;
                target = next;
                drawFrame(next);
                arrived();
                return;
            }
            if (!fresh && next.sameGeometry(target)) {
                // A redraw during a motion leaves its geometry alone; the motion ends at this frame.
                if (morphBase == null) drawFrame(presented, settledCover != null ? settledCover : presented);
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
                boolean softFade = start.opacity > 0 && kind != null && kind.startsWith("slide");
                Runnable go = () -> play("none".equals(kind) ? 0 : CARD_ENTER_MS, CARD_IN,
                        t -> {
                            CardMotion.Frame f = start.toward(next, t);
                            if (softFade) f = f.transformed(0, 0, 1, Math.min(1f, t * 2.8f) * next.opacity);
                            morph(f);
                        }, () -> {
                            endMorph();
                            if (settledCover != null) presented = next;
                            else drawFrame(next);
                            arrived();
                            attention();
                        });
                if (!"none".equals(kind) && ValueAnimator.areAnimatorsEnabled()) {
                    arriving = true;
                    CardMotion.Frame initial = softFade ? start.transformed(0, 0, 1, 0) : start;
                    startMorph(initial, next);
                    afterLayout(go);
                } else go.run();
            } else if (resize || continuing) {
                settledCover = null;
                String kind = (String)appearance.get(next.full == 1 ? "transition_expand" : "transition_minimize");
                CardMotion.Frame from = previous != null ? previous : next;
                // One layout, then transforms; the window covers both frames, so the video keeps one surface. A camera
                // card stays laid out compact in both directions and draws the fullscreen fraction by transforms
                // (T14), so neither end of the motion changes what is on screen.
                CardMotion.Frame base = view.cameraCard && next.full != 0 && from.full == 0 ? from : next;
                Runnable go = () -> play("none".equals(kind) ? 0 : CARD_RESIZE_MS, CARD_RESIZE,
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
            } else if (previous != null && !previous.sameGeometry(next) && ValueAnimator.areAnimatorsEnabled()) {
                // Smoothly glide stacked cards into their new slot instead of teleporting.
                boolean resized = startMorph(previous, next);
                Runnable go = () -> play(CARD_MOVE_MS, CARD_IN,
                        t -> morph(previous.toward(next, t)),
                        () -> {
                            endMorph();
                            if (settledCover != null) presented = next;
                            else drawFrame(next);
                        });
                if (resized) afterLayout(go);
                else go.run();
            } else {
                settledCover = null;
                drawFrame(next);
            }
        }
        BackRegistration back;
        CardSpec backSpec, armed;
        int armedKey, armedButton;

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
                        if (owner && hasWindowFocus() && !handleChipBack()) cards.back(spec, SystemClock.uptimeMillis());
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
            else startOnControls(this);
            syncBack();
        }

        @Override public boolean dispatchKeyEvent(KeyEvent event) {
            int key = event.getKeyCode();
            if (!KeyPolicy.isCardKey(key)) return false;
            if (!owner || !hasWindowFocus() || cards.focusOwner() != view.spec) return true;
            if (event.getAction() == KeyEvent.ACTION_DOWN && cards.hudOpen()) bumpHudIdleTimer();
            // Down leaves for the HUD only after the last row. An already focused chip
            // still owns all directions, even if the covered card has another row.
            boolean inGrid = !browsing && view.nextButton(key) >= 0;
            if (chipKey(this,event,!browsing && isMonitor && !inGrid && key == KeyPolicy.DOWN)) {
                armed = null;
                return true;
            }
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0) {
                    armed = view.spec;
                    armedKey = key;
                    armedButton = view.selected();
                }
                boolean horizontal = key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT;
                if (horizontal || key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_DOWN) {
                    if (horizontal && view.isSwitching() && (browsing || isMonitor && !inGrid && cards.hudOpen())) {
                        queuedKey = key;
                        return true;
                    }
                    if (inGrid) {
                        view.selectButton(view.nextButton(key));
                        return true;
                    }
                    if (cards.monitorDirection(view.spec, key)) return true;
                    if (!navigate(this, key, horizontal) && isMonitor && key != KeyPolicy.DOWN
                            && chipKey(this, event, true)) armed = null;
                }
            } else if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) {
                if (key == KeyEvent.KEYCODE_BACK && Build.VERSION.SDK_INT < 33) {
                    if (!handleChipBack()) cards.back(view.spec, SystemClock.uptimeMillis());
                } else if (armed == view.spec && armedKey == key &&
                        (key == KeyEvent.KEYCODE_ENTER || key == KeyEvent.KEYCODE_DPAD_CENTER
                                || key == KeyEvent.KEYCODE_NUMPAD_ENTER)) {
                    if (armedButton == view.selected()) {
                        if (browsing && view.selectedIsEvent()) {
                            // An invisible action should never fire while browsing feeds.
                            cards.monitorDirection(view.spec, KeyPolicy.DOWN);
                        } else if (cards.press(view.spec, armedButton)) {
                            view.markPressed(armedButton);
                        }
                    }
                }
                armed = null;
            }
            return true;
        }

        void advanceQueued() {
            int next = queuedKey;
            queuedKey = 0;
            if (next != 0 && owner && (browsing || cards.hudOpen()) && cards.focusOwner() == view.spec)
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
            if (wallWeb != null) {
                wallWeb.release();
                wallWeb = null;
            }
            if (view != null) view.closeWebPage();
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
            if (closed) return;
            for (Window window : windows.values())
                if (window.view != null) window.view.fontsReady();
            chipRevision = -1;
            changed();
        }));
        Fonts.shared = fonts;
        wm = (WindowManager) service.getSystemService(Context.WINDOW_SERVICE);
        android.app.ActivityManager system = service.getSystemService(android.app.ActivityManager.class);
        android.app.ActivityManager.MemoryInfo memory = new android.app.ActivityManager.MemoryInfo();
        system.getMemoryInfo(memory);
        webPages = WebRules.pageLimit(system.isLowRamDevice() ? 0 : memory.totalMem >> 20);
        ambient = new AmbientDisplay(service, wm);
        edgeGlow = new EdgeGlowOverlay(service, wm, this::changed);
        cards = new CardBoard(settings, events, service, this, System::currentTimeMillis);
        spool = new File(service.getCacheDir(), "card-stills");
        spool.mkdirs();
        File[] old = spool.listFiles();
        if (old != null) for (File file : old) file.delete();
        main.post(tick);
        chips.onChanged(chipRedraw::changed);
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (closed) return;
            cards.tick();
            render();
            main.postDelayed(this, 500);
        }
    };

    @Override public void buttonConfirmed(CardSpec spec, int index, String receipt) {
        main.post(() -> {
            Window w = windows.get(spec.id);
            if (!closed && w != null && w.view != null && w.view.spec == spec
                    && cards.currentConfirmation(spec, receipt)) w.view.markConfirmed(index);
        });
    }

    @Override public void realCardRendered() { service.realSurfaceRendered(); }

    @Override public void settingsInterrupted() { service.interruptShowcase(); }

    @Override public void changed() {
        main.removeCallbacks(redraw);
        if (!closed) main.post(redraw);
    }

    /** A stored chip shares the cards' redraw. The tick stays the safety net. */
    private final ChipRedraw chipRedraw = new ChipRedraw(SystemClock::uptimeMillis,
            at -> { if (!closed) main.postAtTime(redraw, at); }, () -> main.removeCallbacks(redraw));

    static Bitmap decode(byte[] bytes) { return decode(bytes, 1280); }

    /** Longest edge of a wall cell's snapshot: a page keeps up to 16 of them, so about 26 MiB at most. */
    static final int WALL_STILL_EDGE = 640;

    static Bitmap decodeStill(byte[] bytes) { return decode(bytes, WALL_STILL_EDGE); }

    static final class DecodedPicture {
        final Bitmap bitmap;
        final android.graphics.drawable.Drawable drawable;
        final int width, height;

        DecodedPicture(Bitmap bitmap, android.graphics.drawable.Drawable drawable, int width, int height) {
            this.bitmap = bitmap;
            this.drawable = drawable;
            this.width = width;
            this.height = height;
        }
    }

    static DecodedPicture decodePicture(byte[] bytes, boolean allowAnimation) {
        if (allowAnimation && Build.VERSION.SDK_INT >= 28) {
            GifInspector.Result gif = GifInspector.inspect(bytes);
            if (gif.animatable()) {
                int[] target = GifInspector.targetSize(gif.width, gif.height);
                try {
                    android.graphics.drawable.Drawable drawable = android.graphics.ImageDecoder.decodeDrawable(
                            android.graphics.ImageDecoder.createSource(java.nio.ByteBuffer.wrap(bytes)),
                            (decoder, info, src) -> {
                                android.util.Size sz = info.getSize();
                                if (sz.getWidth() > target[0] || sz.getHeight() > target[1]) {
                                    decoder.setTargetSize(target[0], target[1]);
                                }
                            });
                    if (drawable instanceof android.graphics.drawable.AnimatedImageDrawable) {
                        return new DecodedPicture(null, drawable, target[0], target[1]);
                    }
                } catch (IOException | RuntimeException | OutOfMemoryError ignored) {
                    // Fall back to static Bitmap decode below.
                }
            }
        }
        Bitmap b = decode(bytes);
        return b == null ? null : new DecodedPicture(b, null, b.getWidth(), b.getHeight());
    }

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

    @Override public void scrubPrivate() {
        privacyVersion++;
        workers.getQueue().clear();
        HttpURLConnection[] inflight = downloads.toArray(new HttpURLConnection[0]);
        if (inflight.length > 0) new Thread(() -> {
            for (HttpURLConnection request : inflight) request.disconnect();
        }, "herald-cancel-stills").start();
        main.postAtFrontOfQueue(redraw);
    }

    private byte[] fetch(String url, Map<String, String> headers, long end, long version) throws IOException {
        if (version != privacyVersion || cards.guest()) throw new IOException();
        long available = end - SystemClock.elapsedRealtime();
        if (available <= 0) throw new IOException();
        String[] split = WebRtcSessions.splitUrlCredentials(url);
        String cleanUrl = split[0] == null ? url : split[0];
        HttpURLConnection connection = (HttpURLConnection) new URL(cleanUrl).openConnection();
        downloads.add(connection);
        try {
            if (version != privacyVersion) throw new IOException();
            connection.setConnectTimeout((int) available);
            connection.setReadTimeout((int) available);
            connection.setInstanceFollowRedirects(false);
            RequestHeaders.applyForOrigin(cleanUrl, cleanUrl, WebRtcSessions.basicAuth(split[1]),
                    headers, connection::setRequestProperty);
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
        } finally { downloads.remove(connection); connection.disconnect(); }
    }

    @Override public void loadImage(CardSpec spec) {
        long version = privacyVersion;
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
                    ImageStore.Picture<DecodedPicture> still = images.load(spec, url -> {
                        byte[] body = fetch(url, RequestHeaders.of(spec.image), deadline, version);
                        main.removeCallbacks(timeout);
                        return body;
                    }, bytes -> decodePicture(bytes, spec.video == null));
                    if (timedOut.get() || version != privacyVersion || !cards.owns(spec)) return;
                    DecodedPicture pic = still.bitmap;
                    file = File.createTempFile("still-", ".img", spool);
                    Files.write(file.toPath(), still.bytes);
                    File saved = file;
                    main.post(() -> {
                        if (closed || timedOut.get() || !cards.owns(spec)) { saved.delete(); return; }
                        stills.put(spec, saved);
                        Window w = windows.get(spec.id);
                        if (w != null && w.view.spec == spec && service.screenOn()) picture(w, pic);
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

    private void picture(Window w, DecodedPicture pic) {
        if (pic.bitmap != null) w.view.picture(pic.bitmap);
        else w.view.picture(pic.drawable, pic.width, pic.height);
        w.pictured = true;
    }

    private void restore(Window w) {
        CardSpec spec = w.view.spec;
        File file = stills.get(spec);
        if (file == null || w.loading || w.pictured) return;
        w.loading = true;
        try {
            workers.execute(() -> {
                DecodedPicture result = null;
                try { result = decodePicture(Files.readAllBytes(file.toPath()), spec.video == null); }
                catch (IOException | RuntimeException ignored) { }
                DecodedPicture pic = result;
                main.post(() -> {
                    if (closed || !service.screenOn() || !cards.owns(spec) || windows.get(spec.id) != w || w.view.spec != spec) return;
                    if (pic == null) cards.media(spec, "failed");
                    else { picture(w, pic); changed(); }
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
        p.alpha = ambient.passiveAlpha(1, 0f);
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
        chipRedraw.drawing(); // Before the board is read: a chip stored from here on asks for its own redraw.
        synchronized (cards) {
            if (paintedPrivacy != privacyVersion) {
                paintedPrivacy = privacyVersion;
                clearRetiring();
                for (Window window : windows.values()) { window.cancelMotion(); window.release(); remove(window); }
                windows.clear();
                for (ChipBar bar : bars.values()) { bar.cancelExit(); remove(bar); }
                bars.clear();
                chipRevision = -1;
            }
            if (!service.screenOn() || !service.overlayAllowed() || cards.guest()) clearRetiring();
            boolean enabled = service.screenOn() && service.overlayAllowed();
            List<CardBoard.Entry> visible = enabled ? cards.showing() : new ArrayList<>();
            Map<String,Object> display = settings.hudDisplay();
            List<Map<String,Object>> chipRows;
            try { chipRows = chips.rows(); }
            catch (Api.Failure unavailable) { chipRows = java.util.Collections.emptyList(); }
            scheduleChipDeadline(chipRows);
            boolean attachedCard = visible.stream().anyMatch(e -> e.attached);
            chipRows = cards.withLocalRows(cards.visibleChips(chipRows, (String)display.get("chip_visibility"), attachedCard));
            boolean clock = Boolean.TRUE.equals(display.get("clock_enabled"))
                    && cards.showIndicator((String)display.get("clock_visibility"), attachedCard);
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
            boolean paused = cards.pauseToUseButtons(), hudOpen = enabled && cards.hudOpen();
            if (hudOpen) cards.hudDrawn(chipRows.stream().noneMatch(row -> row.get("button") != null));
            CardSpec focus = cards.focusOwner();
            String hudCamera = cards.hudCamera();
            Map<String,Object> chipLook = settings.chipVisual(null);
            for (CardBoard.Entry e : visible) {
                Window w = windows.computeIfAbsent(e.spec.id, id -> new Window(service, e.position));
                boolean pill = cards.pill(e);
                int remaining = cards.stackCount(e);
                w.safe = cards.needsSafePlacement(e);
                boolean expanded = !pill && e.expanded && !w.safe, same = w.view != null && w.view.bound == e.spec;
                Map<String,Object> style = face(e, same && !pill ? w.view.webPage() : null, expanded, remaining);
                boolean restyled = same &&
                        (w.view.pill != pill || w.view.remaining != remaining || !style.equals(w.appearance));
                if (w.view == null || w.view.bound != e.spec || restyled) {
                    w.perf = (e.spec.video != null || e.spec.wall != null)
                            ? new CameraPerf.Window(android.os.SystemClock::elapsedRealtime,
                                    android.util.Log.isLoggable(CameraPerf.TAG, android.util.Log.DEBUG)
                                            ? line -> android.util.Log.d(CameraPerf.TAG, line) : null,
                                    service.mediaDiagnostics())
                            : null;
                    boolean switching = !restyled && w.preload != null && w.preload.monitor == e.monitor;
                    CardView previous = switching ? w.view : null;
                    WebPage page = w.view == null || pill ? null : w.view.takeWebPage(e.spec);
                    if (!same) style = face(e, page, expanded, remaining);
                    if (!switching) {
                        if (w.view != null) w.cancelMotion();
                        w.release();
                        if (e.monitor != null) w.preload = new MonitorPreload(service,service,e.monitor);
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
                        if (w.wallWeb != null) {
                            w.wallWeb.release();
                            w.wallWeb = null;
                        }
                    }
                    if (!switching && e.monitor != null && e.monitor.wall()) fetchWallSnapshots(w, e.monitor);
                    if (!switching && w.preload != null) w.preload.select(e.streamIndex,e.streamDirection);
                    w.streamIndex = e.streamIndex;
                    w.settledCover = null;
                    w.removeAllViews();
                    String categoryName = e.spec.category;
                    if ("category".equals(e.appearance.fields.get("label"))) {
                        for (Map<String, Object> row : settings.categories()) {
                            if (e.spec.category.equals(row.get("id"))) categoryName = (String) row.get("name");
                        }
                    }
                    // A same-ID replacement (a client switching a monitor's mode) keeps the selected button.
                    String keptButton = w.view != null && w.view.spec.id.equals(e.spec.id) ? w.view.selectedButtonId() : null;
                    w.view = new CardView(service, e, style, size.x, size.y, categoryName, images, () -> cards.media(e.spec, "shown"),
                            pill, remaining);
                    if (page != null) w.view.setWebPage(page);
                    if (keptButton != null) w.view.selectButtonId(keptButton);
                    w.view.onGeometryChanged = this::changed;
                    w.addView(w.view.decoration);
                    w.addView(w.view);
                    if (previous != null) w.view.switchFrom(previous,e.streamDirection,w::advanceQueued);
                    w.loading = w.pictured = false;
                }
                w.appearance = style;
                w.view.setExpanded(expanded, size.x);
                boolean wasOwner = w.owner;
                w.owner = e.spec == focus;
                w.gainedOwner = !wasOwner && w.owner;
                w.isMonitor = e.monitor != null;
                w.browsing = e.monitor != null && !e.controls;
                boolean cameraFocus = w.owner && (!hudOpen || !w.isMonitor || e.spec.id.equals(hudCamera));
                w.view.buttonFocus(cameraFocus, paused, w.browsing);
                w.view.hudFocus(cameraFocus && hudOpen && w.isMonitor && !e.expanded, chipLook);
                if (!pill && e.shared != null) w.view.showReply(cards.replyLabel(e.spec));
                w.syncBack();
                if (w.view.edgeGlowOnly) continue;
                boolean full = "fullscreen".equals(w.view.placement);
                boolean wrap = !full && "pill".equals(w.view.layout)
                        && !"full".equals(e.appearance.fields.get("size"));
                w.view.prepareMeasure();
                w.view.measure(View.MeasureSpec.makeMeasureSpec(w.view.width,
                                wrap ? View.MeasureSpec.AT_MOST : View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(size.y, full ? View.MeasureSpec.EXACTLY : View.MeasureSpec.AT_MOST));
                stacks.computeIfAbsent(w.view.placement, key -> new ArrayList<>()).add(w);
            }
            shareWebPages();
            for (List<Window> stack : stacks.values()) position(stack, size, gap);
            boolean safePlacement = visible.stream().anyMatch(cards::needsSafePlacement);
            if (safePlacement) {
                renderChips(size, chipRows, clock);
                placeSafely(visible, size);
            }
            for (java.util.Iterator<CardBoard.Entry> it = visible.iterator(); it.hasNext(); ) {
                CardBoard.Entry e = it.next();
                if (cards.mayPresent(e.spec)) continue;
                it.remove();
                Window removed = windows.remove(e.spec.id);
                if (removed != null) {
                    removed.cancelMotion();
                    removed.release();
                    remove(removed);
                }
            }
            List<Window> passive = new ArrayList<>();
            List<int[]> faces = new ArrayList<>();
            for (Window w : windows.values()) {
                if (!w.passive()) continue;
                passive.add(w);
                faces.add(bounds(w.nextFrame, w.nextFrame));
            }
            EdgeGlowOverlay.Result glow = edgeGlow.prepare(visible, enabled, service.pairingVisible(), size, faces);
            ambient.prepare(display, visible, enabled, !chipRows.isEmpty() || clock || !retiring.isEmpty()
                    || !windows.isEmpty(), service.pairingVisible(), edgeGlow.windowAlpha());
            shareOpacity(passive, faces);
            for (CardBoard.Entry e : visible) {
                Window w = windows.get(e.spec.id);
                if (w == null || !w.view.edgeGlowOnly || e.spec.showBefore == 0) continue;
                if (glow.up == e.spec) {
                    if (!e.attached && cards.comesUp(e, w.view.bound)) cards.attached(e.spec, System.currentTimeMillis());
                } else if (glow.failed == e.spec) {
                    w.cancelMotion();
                    w.release();
                    remove(w);
                    windows.remove(e.spec.id);
                    cards.failed(e.spec);
                }
            }
            for (CardBoard.Entry e : visible) {
                Window w = windows.get(e.spec.id);
                if (w == null) continue;
                if (w.view.edgeGlowOnly) {
                    if (e.spec.showBefore == 0 && !e.attached && cards.comesUp(e, w.view.bound)) {
                        cards.attached(e.spec, System.currentTimeMillis());
                    }
                    continue;
                }
                if (!cards.comesUp(e, w.view.bound)) {
                    w.cancelMotion();
                    w.release();
                    remove(w);
                    windows.remove(e.spec.id);
                    continue;
                }
                try {
                    boolean fresh = w.layout == null;
                    w.present(w.nextFrame,fresh);
                    if (w.gainedOwner && w.isAttachedToWindow()) {
                        w.gainedOwner = false;
                        w.requestFocus();
                    }
                    if (w.perf != null) w.perf.attach();
                    if (fresh || !e.attached || e.retryAt > 0) {
                        if (!cards.comesUp(e, w.view.bound)) {
                            w.cancelMotion();
                            w.release();
                            remove(w);
                            windows.remove(e.spec.id);
                            continue;
                        }
                        cards.attached(e.spec, System.currentTimeMillis());
                    }
                    if (w.view.pill || !cards.owns(e.spec) || !"showing".equals(e.state)) continue;
                    if (e.spec.video != null && w.video == null) {
                        MonitorPreload pool = w.preload;
                        String diagMode = e.monitor == null ? "card"
                                : ("rotate".equals(e.monitor.mode) && e.monitor.streams.size() > 1 ? "rotate" : "monitor");
                        VideoCard card = new VideoCard(w.view, cards, service,
                                () -> { if (pool != null) pool.ready(); }, this::shedStandbys,
                                w.tile(e.streamIndex, 0, e.streamIndex, e.spec, e.monitor == null ? "card" : "rotate", diagMode));
                        w.video = card;
                        int index = e.streamIndex;
                        w.whenArrived(() -> { if (w.video == card) card.startWarm(pool == null ? null : pool.takeWithMeta(index)); });
                    }
                    if (e.spec.wall != null && w.wall == null) {
                        CardSpec page = e.spec;
                        WallCell.Report report = new WallCell.Report(
                                seq -> cards.videoMedia(page, "playing", false, null, null, seq),
                                (failure, seq) -> cards.videoMedia(page, "failed", false, failure, null, seq),
                                page.wall.size(), e.monitor != null && e.monitor.isTour());
                        WebRtcWall shared = null;
                        String sharedOrigin = WebRtcSessions.sharedWallOrigin(page.wall);
                        if (sharedOrigin != null && w.view.wallGrid != null) {
                            try {
                                shared = new WebRtcWall(service, service, sharedOrigin,
                                        w.view.wallGrid.tileFractions(), w.view.wallGrid.cropMedia());
                                shared.attachTo(w.view.wallGrid);
                                w.wallWeb = shared;
                            } catch (java.io.IOException | RuntimeException fallback) {
                                android.util.Log.w("Herald", "shared webrtc wall unavailable: " + fallback.getMessage());
                                if (shared != null) shared.release();
                                shared = null;
                            }
                        }
                        w.wall = new ArrayList<>();
                        for (int i = 0; i < page.wall.size(); i++) {
                            if (e.monitor != null && w.view.wallGrid != null)
                                w.view.wallGrid.still(i, w.wallStills.get(e.streamIndex * e.monitor.max + i));
                            WallCell c = new WallCell(w.view, i, page.wall.get(i), service, report,
                                    w.tile(e.streamIndex, i, e.streamIndex * (e.monitor == null ? page.wall.size() : e.monitor.max) + i,
                                            page.wall.get(i), "wall", "wall"), shared);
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
            if (!safePlacement) renderChips(size, chipRows, clock);
            boolean hudOpenNow = enabled && cards.hudOpen();
            int idleSec = display.get("hud_idle_timeout") instanceof Number
                    ? ((Number) display.get("hud_idle_timeout")).intValue() : 0;
            if (!hudOpenNow) {
                main.removeCallbacks(hudIdleClose);
                hudWasOpen = false;
                wasWatching = false;
                lastFocus.clear();
                lastChip = null;
                lastHudIdleSec = idleSec;
            } else {
                // The start on Quick Controls takes the remote from the camera, so it comes first.
                for (Window w : new ArrayList<>(windows.values())) startOnControls(w);
                boolean watching = watchingCamera();
                if (!hudWasOpen || idleSec != lastHudIdleSec || wasWatching && !watching) {
                    hudWasOpen = true;
                    lastHudIdleSec = idleSec;
                    bumpHudIdleTimer();
                }
                wasWatching = watching;
            }
            syncHudClose(hudOpenNow && cards.focusOwner() == null && !service.pairingVisible(),
                    (String) display.get("hud_close_visibility"), size);
        }
        // After the cards lock: the shortcut and the add-on's config read the board themselves.
        main.removeCallbacks(refreshShortcut);
        main.post(refreshShortcut);
    }

    /** The style a card is drawn with: its own, without a face while its see-through page floats. */
    private static Map<String,Object> face(CardBoard.Entry e, WebPage page, boolean expanded, int remaining) {
        Map<String,Object> style = e.appearance.fields;
        if (page == null || !WebRules.floats(CardView.bareWeb(e.spec, style, remaining), true, page.clear(), expanded,
                WebRules.faceAsked(e.spec))) return style;
        Map<String,Object> floating = new HashMap<>(style);
        floating.putAll(WebRules.FLOATING);
        return floating;
    }

    /** The web cards that arrived last have a live page; the others wait for one to leave. */
    private void shareWebPages() {
        Map<Long,Window> pages = new HashMap<>();
        for (Window w : windows.values()) if (w.view.hasWebPage()) pages.put(w.position, w);
        List<Long> live = new ArrayList<>(WebRules.live(pages.keySet(), webPages));
        // Close before opening, so their memory is free by then.
        for (Window w : pages.values()) if (!live.contains(w.position)) w.view.liveWebPage(false, null);
        java.util.Collections.reverse(live);
        for (long position : live) pages.get(position).view.liveWebPage(true, this::webPageStopped);
    }

    /** The current limit of live web pages. */
    int webPages() { return webPages; }

    /** A page's browser is gone, and with it every other page. True: they are closed here, and the newest one opens again. */
    private boolean webPageStopped() {
        if (webPagesClosing) return true;
        int live = 0;
        for (Window w : windows.values()) if (w.view != null && w.view.hasLiveWebPage()) live++;
        int limit = WebRules.limitAfterStop(live, webPages);
        if (limit == webPages) return false;
        webPages = limit;
        webPagesClosing = true;
        // Not now: a page can't be destroyed inside its own callback.
        main.post(() -> {
            webPagesClosing = false;
            for (Window w : windows.values()) if (w.view != null) w.view.liveWebPage(false, null);
            changed();
        });
        return true;
    }

    private final Runnable refreshShortcut = this::refreshShortcutNow;

    private void refreshShortcutNow() { RemoteShortcutHost.refresh(service); }

    /**
     * Gives each click-through card the most opacity Android still passes touches through. Stacked cards sit side by
     * side, so a card counts another one only where their faces meet: usually a leaving card under its replacement.
     * Soft shadows, and a clock or chip row in the same corner as a card, are left out. Counting those would fade
     * the whole card, so a tap in that thin overlap may not reach the app below.
     */
    private void shareOpacity(List<Window> passive, List<int[]> faces) {
        for (Window w : retiring.values()) {
            passive.add(w);
            faces.add(w.leaving);
        }
        for (int i = 0; i < faces.size(); i++)
            passive.get(i).passiveAlpha(ambient.passiveAlpha(PassiveOverlay.layers(faces, i),
                    edgeGlow.windowAlpha(faces.get(i))));
    }

    /** Clock and chip rows span the screen at its top or bottom edge, so they share their opacity with the glow there. */
    private float rowOpacity(String position, Point size) {
        int y = position.startsWith("top") ? 0 : size.y - 1;
        return ambient.passiveAlpha(1, edgeGlow.windowAlpha(new int[]{0, y, size.x, y + 1}));
    }

    /** The screen area that covers both frames. */
    private static int[] bounds(CardMotion.Frame a, CardMotion.Frame b) {
        return new int[]{Math.round(Math.min(a.x, b.x)), Math.round(Math.min(a.y, b.y)),
                Math.round(Math.max(a.x + a.width, b.x + b.width)), Math.round(Math.max(a.y + a.height, b.y + b.height))};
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
        long version = privacyVersion;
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
                        try { bitmap = images.load(cell, url -> fetch(url, RequestHeaders.of(cell.image), deadline, version), Overlay::decodeStill).bitmap; }
                        catch (IOException | RuntimeException failed) { return; }
                        WallGrid.Still still = new WallGrid.Still(bitmap, cell.previewTimestamp, true);
                        main.post(() -> {
                            if (closed || version != privacyVersion || w.preload == null || w.preload.monitor != monitor) return;
                            WallGrid.Still kept = w.wallStills.get(key);
                            if (kept == null || kept.seconds < still.seconds) {
                                w.wallStills.put(key, still);
                                // A wall that stays on one page never prunes on a turn; drop it at expiry.
                                long expires = (still.seconds + CardSpec.PREVIEW_AGE_SECONDS + 1) * 1000
                                        - System.currentTimeMillis();
                                main.postAtTime(() -> w.wallStills.remove(key, still), w.stillToken,
                                        SystemClock.uptimeMillis() + Math.max(0, expires));
                            }
                            if (w.streamIndex == index && w.view != null && w.view.wallGrid != null) {
                                w.whenArrived(() -> {
                                    if (w.streamIndex == index && w.view != null && w.view.wallGrid != null)
                                        w.view.wallGrid.still(slot, still);
                                });
                            }
                        });
                    });
                } catch (RejectedExecutionException busy) { return; }
            }
        }
    }

    /** Sheds warm standby players on memory pressure without disturbing the active foreground stream. */
    void shedPreloads() {
        main.post(this::shedStandbys);
    }

    private boolean shedStandbys() {
        boolean released = false;
        for (Window window : windows.values())
            if (window.preload != null) released |= window.preload.shed();
        return released;
    }

    private static int[] screenInsets(WindowManager manager) {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                android.graphics.Insets i = manager.getCurrentWindowMetrics().getWindowInsets().getInsetsIgnoringVisibility(
                        android.view.WindowInsets.Type.systemBars() | android.view.WindowInsets.Type.displayCutout());
                return new int[]{i.left, i.top, i.right, i.bottom};
            } catch (RuntimeException unavailable) { /* Some overlay contexts have no activity metrics. */ }
        }
        return new int[4];
    }

    private static void reserveView(View view, List<int[]> occupied) {
        if (view == null || !view.isShown() || view.getAlpha() == 0 || view.getWidth() <= 0) return;
        int[] at = new int[2];
        view.getLocationOnScreen(at);
        occupied.add(new int[]{at[0], at[1], view.getWidth(), view.getHeight()});
    }

    private void placeSafely(List<CardBoard.Entry> visible, Point size) {
        List<int[]> occupied = new ArrayList<>();
        int[] insets = screenInsets(wm);
        reserveView(tooltip, occupied);
        reserveView(hudClose, occupied);
        for (Map.Entry<String,ChipBar> row : bars.entrySet()) {
            ChipBar bar = row.getValue();
            if (!bar.reserveFaces(occupied)) {
                // First layout has no screen coordinates. Reserve the band until the measured faces arrive.
                int h = Math.max(size.y / 9, bar.getMeasuredHeight());
                occupied.add(new int[]{0, row.getKey().startsWith("top") ? 0 : size.y - h, size.x, h});
                bar.postOnAnimation(redrawAfterMeasurement);
            }
        }
        List<CardBoard.Entry> order = new ArrayList<>();
        for (CardBoard.Entry e : visible) {
            Window w = windows.get(e.spec.id);
            if (w.view.edgeGlowOnly) continue;
            if (w.safe) order.add(e);
            else if (w.nextFrame != null) {
                CardMotion.Frame f = w.nextFrame;
                occupied.add(new int[]{Math.round(f.x), Math.round(f.y), Math.round(f.width), Math.round(f.height)});
            }
        }
        order.sort(java.util.Comparator.comparingInt((CardBoard.Entry e) -> {
            Window w = windows.get(e.spec.id);
            if (cards.reading(e) || w.owner && w.presented != null) return 0;
            return e.spec.immediate() ? 1 : 2;
        }).thenComparingInt(e -> -e.spec.rank()).thenComparingLong(e -> e.position));
        for (CardBoard.Entry e : order) {
            Window w = windows.get(e.spec.id);
            int[] edges = w.view.insets;
            int[] requested = outerSize(w.view, edges);
            int[] fixed = (w.owner || cards.reading(e)) && w.presented != null && w.presented.full == 0
                    ? new int[]{Math.round(w.presented.x) - edges[0], Math.round(w.presented.y) - edges[1]} : null;
            SafePlacement area = new SafePlacement(size.x, size.y, insets, cards.safeArea(), occupied);
            int[] r = area.place(w.view.placement, requested, null, fixed, false);
            if (r == null) {
                int max = Math.min(w.view.getMeasuredWidth(), Math.round(size.x * .24f));
                w.view.measure(View.MeasureSpec.makeMeasureSpec(max, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(size.y, View.MeasureSpec.AT_MOST));
                r = area.place(w.view.placement, requested, outerSize(w.view, edges), fixed, e.spec.immediate());
            }
            if (r == null) {
                visible.remove(e);
                windows.remove(e.spec.id);
                w.cancelMotion();
                w.release();
                remove(w);
                cards.noSafeSlot(e.spec);
                continue;
            }
            occupied.add(r);
            w.nextFrame = new CardMotion.Frame(r[0] + edges[0], r[1] + edges[1],
                    w.view.getMeasuredWidth(), w.view.getMeasuredHeight(), 1, 0);
        }
    }

    private final Runnable redrawAfterMeasurement = this::changed;

    private static int[] outerSize(CardView view, int[] edges) {
        return new int[]{view.getMeasuredWidth() + edges[0] + edges[2], view.getMeasuredHeight() + edges[1] + edges[3]};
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
            if (isTouchableCard(w.view.spec)) {
                // Android caps click-through overlay opacity. Target this window for pointer
                // events inside its bounds (so buttons/video stay full brightness) and let outside touches pass through.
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
        if (w.view != null) w.view.pauseAnimation();
        String kind = (String)w.appearance.get("transition_out");
        if (closed || w.safe || cards.guest() || !service.screenOn() || !service.overlayAllowed() || w.presented == null
                || "none".equals(kind) || !ValueAnimator.areAnimatorsEnabled()) {
            w.release();
            remove(w);
            return;
        }
        if (w.video != null) w.view.freezeVideo();
        if (w.view != null) w.view.freezeWebPage();
        w.release();
        Window old = retiring.put(w.slot,w);
        if (old != null) { old.cancelMotion(); remove(old); }
        w.nextLayout.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        // A card with buttons or video was fully opaque. It lets touches through from here on.
        if (isTouchableCard(w.view.spec)) w.nextLayout.alpha = ambient.passiveAlpha(1, 0f);
        CardMotion.Frame from = w.presented;
        CardMotion.Frame to = CardMotion.edge(from,kind,false,w.view.placement.startsWith("bottom"));
        w.leaving = bounds(from, to);
        boolean resized = ValueAnimator.areAnimatorsEnabled() && w.startMorph(from, to, from);
        Runnable go = () -> w.play(CARD_LEAVE_MS, CARD_OUT, t -> w.morph(from.toward(to,t)), () -> {
            w.endMorph();
            retiring.remove(w.slot,w);
            remove(w);
            // Cards that shared their opacity with this one get it back now rather than at the next tick.
            if (w.view.coversStatus() || ambient.windowAlpha() > 0f || edgeGlow.windowAlpha() > 0f) changed();
        });
        if (resized) w.afterLayout(go);
        else go.run();
    }

    private void clearRetiring() {
        for (Window w : retiring.values()) { w.cancelMotion(); remove(w); }
        retiring.clear();
        for (ChipBar bar : retiringBars.values()) { bar.cancelExit(); remove(bar); }
        retiringBars.clear();
    }

    private boolean coversStatus(Iterable<Window> candidates) {
        for (Window w : candidates) if (w.view != null && w.view.coversStatus()) return true;
        return false;
    }

    private void retireBar(String position, ChipBar bar, boolean animate) {
        if (!animate || closed || cards.guest() || !service.screenOn() || !service.overlayAllowed() || !bar.isShown()
                || !ValueAnimator.areAnimatorsEnabled()) {
            bar.cancelExit();
            remove(bar);
            return;
        }
        ChipBar old = retiringBars.put(position, bar);
        if (old != null && old != bar) { old.cancelExit(); remove(old); }
        bar.exit(position.startsWith("bottom"), () -> {
            if (retiringBars.remove(position, bar)) remove(bar);
        });
    }

    private void renderChips(Point size, List<Map<String,Object>> rows, boolean clock) {
        try {
            Map<String,Object> config = settings.hudDisplay();
            String clockPosition = clock ? (String)config.get("clock_placement") : null;
            if (!service.screenOn() || !service.overlayAllowed()) {
                clearBars(false);
                return;
            }
            if (rows.isEmpty() && clockPosition == null) {
                clearBars(true);
                return;
            }
            long revision = settings.chipVisualRevision();
            java.util.Locale locale = service.getResources().getConfiguration().getLocales().get(0);
            Map<String, Integer> widths = chipWidths(size);
            boolean widthChanged = false;
            for (Map.Entry<String, Integer> entry : widths.entrySet()) {
                if (entry.getValue().equals(chipWidths.get(entry.getKey()))) continue;
                ChipBar existing = bars.get(entry.getKey());
                if (existing == null || !existing.fitsWidth(entry.getValue())) { widthChanged = true; break; }
            }
            boolean rebuild = clock != previousClock || !rows.equals(previousChips) || revision != chipRevision
                    || !size.equals(chipSize) || !locale.equals(chipLocale) || widthChanged;
            chipWidths = widths;
            boolean fullscreenCamera = coversStatus(windows.values()) || coversStatus(retiring.values());
            if (selectedChip != null && (fullscreenCamera || !cards.hudOpen() || cards.hudCamera() != null || service.pairingVisible()
                    || chipOwner == null || !chipOwner.hasWindowFocus())) { leaveChips(); rebuild = true; }
            if (rebuild) {
                int maxChips = (int) config.get("chip_max_visible");
                Map<String,ChipLayout.Group> updated = ChipLayout.groups(rows, (String) config.get("chip_placement"), maxChips);
                if (selectedChip != null) {
                    String prevId = (String) selectedChip.get("id");
                    String prevPos = ChipLayout.positionOf(groups, selectedChip);
                    ChipLayout.Group prevGroup = prevPos == null ? null : groups.get(prevPos);
                    int prevVisIdx = -1;
                    if (prevGroup != null && prevId != null) {
                        for (int i = 0; i < prevGroup.visible.size(); i++) {
                            if (prevId.equals(prevGroup.visible.get(i).get("id"))) { prevVisIdx = i; break; }
                        }
                    }
                    List<Map<String,Object>> actions = ChipLayout.actions(updated);
                    int at = ChipLayout.survivor(actions,selectedChip,selectedIndex);
                    if (!ChipLayout.keepsPress(actions, at, selectedChip)) armedChip = null;
                    if (at < 0) leaveChips();
                    else {
                        selectedIndex = at;
                        selectedChip = actions.get(at);
                        String nextId = (String) selectedChip.get("id");
                        Map<?, ?> nextBtn = (Map<?, ?>) selectedChip.get("button");
                        if (tipConfirmSig != null && !tipConfirmSig.equals(ChipLayout.confirmKey(selectedChip))) {
                            resetConfirm();
                        }
                        if (adjustingChipId != null && (!adjustingChipId.equals(nextId)
                                || nextBtn == null || !Boolean.TRUE.equals(nextBtn.get("step"))
                                && !Boolean.TRUE.equals(nextBtn.get("alt")))) {
                            adjustingChipId = null;
                        }
                        String position = ChipLayout.positionOf(updated,selectedChip);
                        ChipLayout.Group group = updated.get(position);
                        int stride = "grid".equals(settings.chipLayout(position)) ? ChipLayout.gridColumns(position, group) : 1;
                        if (!revealLookPage(position, group, nextId))
                            group.reveal(nextId,chipOffsets.getOrDefault(position,0), maxChips, stride);
                        chipOffsets.put(position,group.offset);
                        int nextVisIdx = -1;
                        for (int i = 0; i < group.visible.size(); i++) {
                            if (nextId.equals(group.visible.get(i).get("id"))) { nextVisIdx = i; break; }
                        }
                        boolean inPlaceUpdate = nextId != null && nextId.equals(prevId)
                                && java.util.Objects.equals(position, prevPos)
                                && prevVisIdx >= 0 && prevVisIdx == nextVisIdx
                                && prevGroup != null && prevGroup.visible.size() == group.visible.size();
                        if (!inPlaceUpdate) {
                            tipSettledAt = SystemClock.uptimeMillis()+ChipBar.MOVE_MS+80;
                            hideTip();
                        }
                    }
                }
                for (Map.Entry<String, ChipLayout.Group> entry : updated.entrySet()) {
                    ChipLayout.Group panel = entry.getValue();
                    if (selectedChip == null || !panel.all.contains(selectedChip))
                        revealLookPage(entry.getKey(), panel, null);
                }
                groups = updated;
                if (clockPosition != null) groups.computeIfAbsent(clockPosition, k -> new ChipLayout.Group());
                pulses.update(groups, SystemClock.uptimeMillis());
                bars.entrySet().removeIf(entry -> {
                    if (groups.containsKey(entry.getKey())) return false;
                    retireBar(entry.getKey(), entry.getValue(), true);
                    return true;
                });
                previousClock = clock;
                previousChips = rows;
                chipRevision = revision;
                chipLocale = locale;
                chipSize.set(size.x, size.y);
            }
            // Center rows go last: they move to a second line when a corner row reaches them.
            List<String> order = new ArrayList<>(groups.keySet());
            order.sort(java.util.Comparator.comparing(position -> position.equals("top") || position.equals("bottom")));
            for (String position : order) {
                ChipLayout.Group shown = groups.get(position);
                ChipBar stale = retiringBars.remove(position);
                if (stale != null) { stale.cancelExit(); remove(stale); }
                ChipBar bar = bars.computeIfAbsent(position, key -> new ChipBar(service));
                // Keep the open HUD at full contrast even during night hours so Quick Controls stay legible.
                boolean nightDim = CardBoard.night(config, System.currentTimeMillis()) && !cards.hudOpen();
                float restAlpha = nightDim ? .6f : 1f;
                bar.setTargetAlpha(restAlpha);
                bar.setVisibility(fullscreenCamera ? View.INVISIBLE : View.VISIBLE);
                if (rebuild) bar.render(shown, settings, images, pulses, size.y, widths.get(position),
                        position.equals(clockPosition) ? config : null, position);
                // Full width plus any edge-shadow overhang: the row's window never resizes during a chip transition,
                // so nothing is cut at its edge while chips move and pill faces stay pinned at `status_edge_inset`.
                int winWidth = bar.isVertical() ? -2 : (bar.outsetX < 0 ? size.x - bar.outsetX : -1);
                WindowManager.LayoutParams p = params(winWidth, -2, position, size);
                p.alpha = rowOpacity(position, size);
                // While the HUD is open, interactive bars do not need pass-through touches; lifting
                // FLAG_NOT_TOUCHABLE keeps Android 12+ from clamping tile/dock opacity at ~80%.
                boolean hudInteractiveBar = cards.hudOpen() && shown.all.stream().anyMatch(r -> r.get("button") != null);
                if (hudInteractiveBar) {
                    p.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
                    p.alpha = 1f;
                } else {
                    // Chip transitions redraw the row every frame; software rendering stutters on a TV box.
                    p.flags |= WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
                }
                int shiftX = 0, shiftY = 0;
                if (Boolean.TRUE.equals(config.get("pixel_shift"))) {
                    long phase = SystemClock.elapsedRealtime() / 120000;
                    shiftX = (int)(phase % 3) * 2;
                    shiftY = (int)(phase / 3 % 3) * 2;
                }
                p.x = bar.outsetX + shiftX;
                p.y = bar.outsetY + shiftY;
                if (position.equals("top") || position.equals("bottom")) {
                    int[] move = centerMove(position, bar, p, size);
                    p.x += move[0];
                    p.y += move[1];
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
                if (hudInteractiveBar && !fullscreenCamera && !hudWasOpen && bar.getParent() != null)
                    service.realSurfaceRendered();
                bar.highlight(selectedChip == null ? null : (String)selectedChip.get("id"));
                if (!bar.isEntering()) bar.setAlpha(restAlpha);
            }
            syncTooltip(size, CardBoard.night(config, System.currentTimeMillis()) && !cards.hudOpen());
        } catch (RuntimeException unavailable) { clearBars(false); }
    }

    /** How far a center row moves {sideways, away from its edge} so it clears the corner rows there and the cameras. */
    private int[] centerMove(String edge, ChipBar center, WindowManager.LayoutParams p, Point size) {
        List<int[]> corners = new ArrayList<>();
        for (String side : new String[]{"_left", "_right"}) {
            ChipBar corner = bars.get(edge + side);
            int[] box = corner == null || !groups.containsKey(edge + side) ? null
                    : rowBox(edge + side, corner, (WindowManager.LayoutParams) corner.getLayoutParams(), size);
            if (box != null) corners.add(box);
        }
        List<int[]> cameras = new ArrayList<>();
        for (Window w : windows.values()) {
            CardMotion.Frame f = w.nextFrame;
            if (f != null && f.full <= 0 && w.view != null && cards.canFocusMonitor(w.view.spec.id))
                cameras.add(new int[]{Math.round(f.x), Math.round(f.y), Math.round(f.width), Math.round(f.height)});
        }
        int[] box = corners.isEmpty() && cameras.isEmpty() ? null : rowBox(edge, center, p, size);
        return box == null ? new int[2] : HudNav.rowMove(edge.equals("top"), box, corners, cameras, size.x, size.y);
    }

    /** Where a row's chips will be on screen, {x, y, width, height}, before its window has been laid out. */
    private static int[] rowBox(String position, ChipBar bar, WindowManager.LayoutParams p, Point size) {
        int[] box = bar.contentBox(p.width, size);
        if (box == null) return null;
        int left = position.endsWith("left") ? p.x : position.endsWith("right") ? size.x - p.x - bar.getWidth()
                : (size.x - bar.getWidth()) / 2 + p.x;
        int top = position.startsWith("top") ? p.y : size.y - p.y - bar.getHeight();
        return new int[]{left + box[0], top + box[1], box[2] - box[0], box[3] - box[1]};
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
                if (w.safe || f == null || f.full > 0 || !(left || right)) continue;
                if (top ? f.y >= band : f.y + f.height <= size.y - band) continue;
                if (left && f.x > .2f * size.x) width = Math.min(width, Math.round(f.x) - gap);
                if (right && f.x + f.width < .8f * size.x) width = Math.min(width, size.x - Math.round(f.x + f.width) - gap);
            }
            widths.put(position, Math.max(1, width));
        }
        return widths;
    }

    private void clearBars(boolean animate) {
        leaveChips();
        for (Map.Entry<String, ChipBar> entry : bars.entrySet()) retireBar(entry.getKey(), entry.getValue(), animate);
        bars.clear();
        if (!animate) {
            for (ChipBar bar : retiringBars.values()) { bar.cancelExit(); remove(bar); }
            retiringBars.clear();
        }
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
        main.removeCallbacks(hudIdleClose);
        main.removeCallbacks(longPressAdjust);
        main.removeCallbacks(optimisticExpire);
        main.removeCallbacks(clearConfirm);
        cancelOptimisticToggleTimers();
        workers.shutdownNow();
        ambient.close();
        edgeGlow.close();
        clearRetiring();
        for (Window w : windows.values()) {
            w.cancelMotion();
            w.release();
            remove(w);
        }
        windows.clear();
        for (File still : stills.values()) still.delete();
        stills.clear();
        clearBars(false);
    }
}
