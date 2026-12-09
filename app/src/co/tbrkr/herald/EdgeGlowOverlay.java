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
import android.graphics.Shader;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.AccelerateDecelerateInterpolator;
import java.util.List;
import java.util.Map;

/**
 * GPU-accelerated perimeter glow overlay for zero-obstruction ambient alerts ("layout: edge_glow"
 * or "edge_glow: top|edges|frame"). Shaders are rebuilt only on size/color/mode change and cached in
 * a hardware layer so the breathing pulse modulates GPU texture alpha with zero per-frame redraws.
 */
final class EdgeGlowOverlay {
    /** Cap window alpha so Android 12+ untrusted-touch rules keep pointer input flowing through the bezel glow. */
    private static final float MAX_WINDOW_ALPHA = 0.35f;
    private final WindowManager windows;
    private final GlowView view;
    private final Runnable onDetach;
    private final float windowAlphaCap;
    private float activeWindowAlpha;
    private boolean attached;
    private String activeMode = "none";
    private int activeColor;
    private ValueAnimator pulse, fade;

    EdgeGlowOverlay(Context context, WindowManager windows, Runnable onDetach) {
        this.windows = windows;
        this.view = new GlowView(context);
        this.onDetach = onDetach;
        windowAlphaCap = Build.VERSION.SDK_INT < 31 ? 0.50f
                : Math.min(MAX_WINDOW_ALPHA, context.getSystemService(android.hardware.input.InputManager.class)
                        .getMaximumObscuringOpacityForTouch() * 0.5f);
    }

    float windowAlpha() { return attached ? activeWindowAlpha : 0f; }

    void prepare(List<CardBoard.Entry> visible, boolean enabled, boolean pairing) {
        if (!enabled || pairing) { dismiss(false); return; }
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
        if (winner == null) { dismiss(true); return; }
        int nextColor = Color.parseColor((String) winner.appearance.fields.get("accent"));
        boolean styleChanged = !winnerMode.equals(activeMode) || nextColor != activeColor;
        activeMode = winnerMode;
        activeColor = nextColor;
        if (fade != null) { fade.cancel(); fade = null; }
        if (styleChanged) view.configure(winnerMode, nextColor);
        if (!attached) {
            WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                    PixelFormat.TRANSLUCENT);
            p.gravity = Gravity.TOP | Gravity.LEFT;
            p.alpha = windowAlphaCap;
            if (Build.VERSION.SDK_INT >= 30) p.setFitInsetsTypes(0);
            else p.flags |= WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
            try {
                view.setLayerType(View.LAYER_TYPE_HARDWARE, null);
                view.setAlpha(ValueAnimator.areAnimatorsEnabled() ? 0f : 0.90f);
                windows.addView(view, p);
                activeWindowAlpha = windowAlphaCap;
                attached = true;
            } catch (WindowManager.BadTokenException | SecurityException denied) {
                close();
                return;
            }
            startEntranceAndPulse();
        } else if (pulse == null) {
            startPulse();
        }
    }

    private void startEntranceAndPulse() {
        stopAnimators();
        if (!ValueAnimator.areAnimatorsEnabled()) {
            view.setAlpha(0.90f);
            return;
        }
        fade = ValueAnimator.ofFloat(0f, 1f);
        fade.setDuration(420);
        fade.setInterpolator(new AccelerateDecelerateInterpolator());
        fade.addUpdateListener(a -> view.setAlpha((float) a.getAnimatedValue()));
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
            view.setAlpha(0.90f);
            return;
        }
        pulse = ValueAnimator.ofFloat(1f, 0.45f);
        pulse.setDuration(1400);
        pulse.setRepeatCount(ValueAnimator.INFINITE);
        pulse.setRepeatMode(ValueAnimator.REVERSE);
        pulse.setInterpolator(new AccelerateDecelerateInterpolator());
        pulse.addUpdateListener(a -> view.setAlpha((float) a.getAnimatedValue()));
        pulse.start();
    }

    private void dismiss(boolean animate) {
        if (!attached) { activeMode = "none"; return; }
        activeMode = "none";
        if (pulse != null) { pulse.cancel(); pulse = null; }
        if (!animate || !ValueAnimator.areAnimatorsEnabled()) { close(); return; }
        if (fade != null) fade.cancel();
        float start = view.getAlpha();
        fade = ValueAnimator.ofFloat(start, 0f);
        fade.setDuration(320);
        fade.addUpdateListener(a -> view.setAlpha((float) a.getAnimatedValue()));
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
        if (attached) {
            try { windows.removeViewImmediate(view); } catch (IllegalArgumentException removed) {}
        }
        view.setLayerType(View.LAYER_TYPE_NONE, null);
        attached = false;
        activeWindowAlpha = 0f;
        if (wasAttached && notify && onDetach != null) onDetach.run();
    }

    void close() {
        activeMode = "none";
        stopAnimators();
        detach(false);
    }

    /** Shared pure-canvas glow drawer also reused by LookPreview inside TV Settings. */
    static final class GlowView extends View {
        private final Paint topPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bottomPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint leftPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint rightPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private String mode = "none";
        private int accentRgb = 0x4FC3F7, accentAlpha = 255;
        private int lastW, lastH;
        private float topDepth, bottomDepth, sideDepth;

        GlowView(Context context) { super(context); }

        void configure(String mode, int accentColor) {
            this.mode = mode == null ? "none" : mode;
            this.accentRgb = accentColor & 0xFFFFFF;
            this.accentAlpha = accentColor >>> 24;
            rebuildShaders(getWidth(), getHeight());
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            rebuildShaders(w, h);
        }

        private void rebuildShaders(int w, int h) {
            lastW = w;
            lastH = h;
            if (w <= 0 || h <= 0 || "none".equals(mode)) return;
            // Soft exponential-feeling 4-stop fade from vibrant bezel edge to transparent interior.
            int c0 = Style.scaleAlpha((0xFF << 24) | accentRgb, accentAlpha);
            int c1 = Style.scaleAlpha((0xA8 << 24) | accentRgb, accentAlpha);
            int c2 = Style.scaleAlpha((0x40 << 24) | accentRgb, accentAlpha);
            int c3 = accentRgb; // alpha 0
            int[] colors = {c0, c1, c2, c3};
            float[] stops = {0f, 0.22f, 0.58f, 1f};
            topDepth = Math.max(24f, h * ("top".equals(mode) ? 0.16f : 0.11f));
            bottomDepth = Math.max(20f, h * 0.10f);
            sideDepth = Math.max(24f, w * ("edges".equals(mode) ? 0.10f : 0.075f));
            topPaint.setShader(new LinearGradient(0, 0, 0, topDepth, colors, stops, Shader.TileMode.CLAMP));
            bottomPaint.setShader(new LinearGradient(0, h, 0, h - bottomDepth, colors, stops, Shader.TileMode.CLAMP));
            leftPaint.setShader(new LinearGradient(0, 0, sideDepth, 0, colors, stops, Shader.TileMode.CLAMP));
            rightPaint.setShader(new LinearGradient(w, 0, w - sideDepth, 0, colors, stops, Shader.TileMode.CLAMP));
        }

        @Override protected void onDraw(Canvas canvas) {
            if ("none".equals(mode) || lastW <= 0 || lastH <= 0) return;
            if ("top".equals(mode) || "frame".equals(mode)) {
                canvas.drawRect(0, 0, lastW, topDepth, topPaint);
            }
            if ("frame".equals(mode)) {
                canvas.drawRect(0, lastH - bottomDepth, lastW, lastH, bottomPaint);
            }
            if ("edges".equals(mode) || "frame".equals(mode)) {
                canvas.drawRect(0, 0, sideDepth, lastH, leftPaint);
                canvas.drawRect(lastW - sideDepth, 0, lastW, lastH, rightPaint);
            }
        }
    }
}
