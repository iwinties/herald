package co.tbrkr.herald;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.Shader;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.AccelerateDecelerateInterpolator;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * GPU-accelerated perimeter glow overlay for zero-obstruction ambient alerts ("layout: edge_glow"
 * or "edge_glow: top|edges|frame"). One thin window per screen edge: a single full-screen window would count
 * against the opacity of every card under Android 12's touch rules (see {@link PassiveOverlay}). Shaders are
 * rebuilt only on size/color/mode change and cached in a hardware layer so the breathing pulse modulates GPU
 * texture alpha with zero per-frame redraws.
 */
final class EdgeGlowOverlay {
    /** Which card owns the attached edge light after prepare(), or which card's light failed to attach. */
    static final class Result {
        static final Result NONE = new Result(null, null);
        final CardSpec up;
        final CardSpec failed;

        Result(CardSpec up, CardSpec failed) {
            this.up = up;
            this.failed = failed;
        }
    }

    /** Cap window alpha so Android 12+ untrusted-touch rules keep pointer input flowing through the bezel glow. */
    static final float MAX_WINDOW_ALPHA = 0.35f;
    private final WindowManager windows;
    /** Left, top, right and bottom. */
    private final GlowView[] views = new GlowView[4];
    /** Where each side's window is now, or null while it is not attached. */
    private final int[][] strips = new int[4][];
    private final Runnable onDetach;
    private final float windowAlphaCap;
    private float glowAlpha;
    private boolean attached;
    private String activeMode = "none";
    private ValueAnimator pulse, fade;

    EdgeGlowOverlay(Context context, WindowManager windows, Runnable onDetach) {
        this.windows = windows;
        for (int side = 0; side < 4; side++) views[side] = new GlowView(context);
        this.onDetach = onDetach;
        windowAlphaCap = Build.VERSION.SDK_INT < 31 ? 0.50f
                : Math.min(MAX_WINDOW_ALPHA, context.getSystemService(android.hardware.input.InputManager.class)
                        .getMaximumObscuringOpacityForTouch() * 0.5f);
    }

    float windowAlpha() { return attached ? windowAlphaCap : 0f; }

    /** The glow's share of the opacity over this rectangle: 0 in the open middle of the screen. */
    float windowAlpha(int[] rect) {
        for (int[] strip : strips) if (strip != null && PassiveOverlay.overlap(strip, rect)) return windowAlphaCap;
        return 0f;
    }

    /** faces holds the resting place of every click-through card, so the glow can stay clear of them. */
    Result prepare(List<CardBoard.Entry> visible, boolean enabled, boolean pairing, Point size, List<int[]> faces) {
        if (!enabled || pairing) { dismiss(false); return Result.NONE; }
        CardBoard.Entry winner = null;
        String winnerMode = "none";
        for (CardBoard.Entry card : visible) {
            Map<String, Object> f = card.appearance.fields;
            String mode = SurfaceStyle.edgeGlowMode((String) f.get("layout"), (String) f.get("edge_glow"));
            if ("none".equals(mode)) continue;
            if (winner == null || card.spec.rank() > winner.spec.rank()
                    || (card.spec.rank() == winner.spec.rank() && card.order > winner.order)) {
                winner = card;
                winnerMode = mode;
            }
        }
        if (winner == null) { dismiss(true); return Result.NONE; }
        int nextColor = Color.parseColor((String) winner.appearance.fields.get("accent"));
        activeMode = winnerMode;
        if (fade != null) { fade.cancel(); fade = null; }
        boolean entering = !attached;
        if (entering) glow(ValueAnimator.areAnimatorsEnabled() ? 0f : 0.90f);
        int[] depths = PassiveOverlay.glowDepths(winnerMode, size.x, size.y, faces);
        int[][] next = PassiveOverlay.glowStrips(depths, size.x, size.y);
        try {
            for (int side = 0; side < 4; side++) place(side, next[side], depths, size, nextColor);
        } catch (WindowManager.BadTokenException | SecurityException denied) {
            close();
            return new Result(null, winner.spec);
        }
        boolean any = false;
        for (int[] strip : strips) if (strip != null) { any = true; break; }
        attached = any;
        if (!any) {
            stopAnimators();
            activeMode = "none";
            return Result.NONE;
        }
        if (entering) startEntranceAndPulse();
        else if (pulse == null) startPulse();
        return new Result(winner.spec, null);
    }

    private void place(int side, int[] next, int[] depths, Point size, int color) {
        GlowView view = views[side];
        if (next == null) { remove(side); return; }
        view.configure(depths, size.x, size.y, next[0], next[1], color);
        if (Arrays.equals(strips[side], next)) return;
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(next[2] - next[0], next[3] - next[1],
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.LEFT;
        p.x = next[0];
        p.y = next[1];
        p.alpha = windowAlphaCap;
        if (Build.VERSION.SDK_INT >= 30) p.setFitInsetsTypes(0);
        else p.flags |= WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
        if (Build.VERSION.SDK_INT >= 34) p.setCanPlayMoveAnimation(false);
        if (strips[side] != null) windows.updateViewLayout(view, p);
        else {
            view.setLayerType(View.LAYER_TYPE_HARDWARE, null);
            windows.addView(view, p);
        }
        strips[side] = next;
        attached = true;
    }

    private void remove(int side) {
        if (strips[side] == null) return;
        try { windows.removeViewImmediate(views[side]); } catch (IllegalArgumentException removed) {}
        views[side].setLayerType(View.LAYER_TYPE_NONE, null);
        strips[side] = null;
    }

    /** The strips breathe together. */
    private void glow(float alpha) {
        glowAlpha = alpha;
        for (GlowView view : views) view.setAlpha(alpha);
    }

    private void startEntranceAndPulse() {
        stopAnimators();
        if (!ValueAnimator.areAnimatorsEnabled()) {
            glow(0.90f);
            return;
        }
        fade = ValueAnimator.ofFloat(0f, 1f);
        fade.setDuration(420);
        fade.setInterpolator(new AccelerateDecelerateInterpolator());
        fade.addUpdateListener(a -> glow((float) a.getAnimatedValue()));
        fade.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                if (fade == animation) {
                    fade = null;
                    if (attached && !"none".equals(activeMode)) startPulse();
                }
            }
        });
        fade.start();
    }

    private void startPulse() {
        if (pulse != null) pulse.cancel();
        if (!ValueAnimator.areAnimatorsEnabled()) {
            glow(0.90f);
            return;
        }
        pulse = ValueAnimator.ofFloat(1f, 0.45f);
        pulse.setDuration(1400);
        pulse.setRepeatCount(ValueAnimator.INFINITE);
        pulse.setRepeatMode(ValueAnimator.REVERSE);
        pulse.setInterpolator(new AccelerateDecelerateInterpolator());
        pulse.addUpdateListener(a -> glow((float) a.getAnimatedValue()));
        pulse.start();
    }

    private void dismiss(boolean animate) {
        if (!attached) { activeMode = "none"; return; }
        activeMode = "none";
        if (pulse != null) { pulse.cancel(); pulse = null; }
        if (!animate || !ValueAnimator.areAnimatorsEnabled()) { close(); return; }
        if (fade != null) fade.cancel();
        fade = ValueAnimator.ofFloat(glowAlpha, 0f);
        fade.setDuration(320);
        fade.addUpdateListener(a -> glow((float) a.getAnimatedValue()));
        fade.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                if (fade == animation) {
                    fade = null;
                    if ("none".equals(activeMode)) detach(true);
                }
            }
        });
        fade.start();
    }

    private void stopAnimators() {
        if (pulse != null) { pulse.cancel(); pulse = null; }
        if (fade != null) { fade.cancel(); fade = null; }
    }

    private void detach(boolean notify) {
        boolean wasAttached = attached;
        for (int side = 0; side < 4; side++) remove(side);
        attached = false;
        if (wasAttached && notify && onDetach != null) onDetach.run();
    }

    void close() {
        activeMode = "none";
        stopAnimators();
        detach(false);
    }

    /**
     * Shared pure-canvas glow drawer also reused by LookPreview inside TV Settings. It draws the whole screen's
     * glow and shows the part under this view, so the strips join without a seam in the corners.
     */
    static final class GlowView extends View {
        // Soft exponential-feeling 4-stop fade from vibrant bezel edge to transparent interior.
        private static final int[] FADE = {0xFF, 0xB8, 0x50, 0};
        private static final float[] STOPS = {0f, 0.25f, 0.62f, 1f};
        /** Left, top, right and bottom. */
        private final Paint[] paints = new Paint[4];
        private int[] depths = new int[4], style = {};
        private int screenW, screenH, offsetX, offsetY;

        GlowView(Context context) { super(context); }

        void configure(int[] depths, int screenW, int screenH, int offsetX, int offsetY, int accentColor) {
            int[] next = {depths[0], depths[1], depths[2], depths[3], screenW, screenH, offsetX, offsetY, accentColor};
            if (Arrays.equals(style, next)) return;
            style = next;
            this.depths = depths;
            this.screenW = screenW;
            this.screenH = screenH;
            this.offsetX = offsetX;
            this.offsetY = offsetY;
            int[] colors = new int[FADE.length];
            for (int i = 0; i < colors.length; i++)
                colors[i] = Style.scaleAlpha((FADE[i] << 24) | (accentColor & 0xFFFFFF), accentColor >>> 24);
            for (int side = 0; side < 4; side++) {
                float x0 = side == 2 ? screenW : 0, y0 = side == 3 ? screenH : 0;
                float x1 = side == 0 ? depths[0] : side == 2 ? screenW - depths[2] : 0;
                float y1 = side == 1 ? depths[1] : side == 3 ? screenH - depths[3] : 0;
                paints[side] = new Paint(Paint.ANTI_ALIAS_FLAG);
                if (depths[side] > 0)
                    paints[side].setShader(new LinearGradient(x0, y0, x1, y1, colors, STOPS, Shader.TileMode.CLAMP));
            }
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            canvas.translate(-offsetX, -offsetY);
            if (depths[0] > 0) canvas.drawRect(0, 0, depths[0], screenH, paints[0]);
            if (depths[1] > 0) canvas.drawRect(0, 0, screenW, depths[1], paints[1]);
            if (depths[2] > 0) canvas.drawRect(screenW - depths[2], 0, screenW, screenH, paints[2]);
            if (depths[3] > 0) canvas.drawRect(0, screenH - depths[3], screenW, screenH, paints[3]);
        }
    }
}
