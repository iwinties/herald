package co.tbrkr.herald;

import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import java.util.List;
import java.util.Map;

/** Own the lowest Herald layer so changing its tint never detaches a playing video. */
final class AmbientDisplay {
    private final WindowManager windows;
    private final View layer;
    private final float maxOpacity;
    private final int screenHeight;
    private int color;
    private int percent;
    private int blurRadius;
    private float windowAlpha;
    private boolean attached;

    AmbientDisplay(Context context, WindowManager windows) {
        this.windows = windows;
        layer = new View(context);
        screenHeight = context.getResources().getDisplayMetrics().heightPixels;
        maxOpacity = Build.VERSION.SDK_INT < 31 ? 1f : context.getSystemService(
                android.hardware.input.InputManager.class).getMaximumObscuringOpacityForTouch();
    }

    boolean crossWindowBlurEnabled() {
        return Build.VERSION.SDK_INT >= 31 && windows.isCrossWindowBlurEnabled();
    }

    void prepare(Map<String,Object> display, List<CardBoard.Entry> visible, boolean enabled,
            boolean otherLayers, boolean pairing, float extraObscuringAlpha) {
        if (!enabled) { close(); return; }
        int nextPercent = (int)display.get("tint_opacity");
        String nextColor = (String)display.get("tint_color");
        // A tint colour with alpha sets the tint itself (rounded to 5, at most 60); tint_opacity stays for #RRGGBB.
        if (nextColor != null && nextColor.length() == 9) nextPercent = Style.opacityOfAlpha(Style.alpha(nextColor), 60);
        int nextBlur = 0;
        CardBoard.Entry winner = null;
        for (CardBoard.Entry card : visible) {
            int opacity = (int)card.appearance.fields.get("backdrop_opacity");
            String blur = (String)card.appearance.fields.get("blur");
            boolean wantsBackdropBlur = !"none".equals(blur)
                    && (opacity > 0 || "center".equals(card.appearance.fields.get("placement")));
            if (opacity == 0 && !wantsBackdropBlur) continue;
            if (winner == null || card.spec.rank() > winner.spec.rank()
                    || card.spec.rank() == winner.spec.rank() && card.order > winner.order) winner = card;
        }
        if (winner != null) {
            if ((int)winner.appearance.fields.get("backdrop_opacity") > 0) {
                nextColor = (String)winner.appearance.fields.get("backdrop_color");
                nextPercent = (int)winner.appearance.fields.get("backdrop_opacity");
            }
            if (crossWindowBlurEnabled()) {
                nextBlur = SurfaceStyle.backdropBlurRadius((String)winner.appearance.fields.get("blur"), screenHeight);
            }
        }
        if (pairing) { nextPercent = 0; nextBlur = 0; }
        if (nextPercent == 0 && nextBlur == 0 && visible.isEmpty() && !otherLayers) { close(); return; }
        int next = Color.parseColor(nextColor) | 0xff000000; // the window alpha carries the opacity
        float cap = extraObscuringAlpha <= 0f || Build.VERSION.SDK_INT < 31 ? maxOpacity
                : (float)Math.max(0d, 1d - (1d - Math.max(0d, maxOpacity - .05d))
                        / Math.max(.05d, 1d - Math.min(extraObscuringAlpha, maxOpacity)));
        float nextAlpha = nextPercent == 0 ? (nextBlur > 0 ? Math.min(.20f, cap) : 0f)
                : Math.min(nextPercent / 100f, cap);
        if (attached && next == color && percent == nextPercent && blurRadius == nextBlur
                && Math.abs(nextAlpha - windowAlpha) < .001f) return;
        int size = nextPercent == 0 && nextBlur == 0 ? 1 : WindowManager.LayoutParams.MATCH_PARENT;
        int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;
        if (nextBlur > 0 && Build.VERSION.SDK_INT >= 31) flags |= WindowManager.LayoutParams.FLAG_BLUR_BEHIND;
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(size, size,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, flags, PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.LEFT;
        if (Build.VERSION.SDK_INT >= 30) p.setFitInsetsTypes(0);
        else p.flags |= WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
        if (nextBlur > 0 && Build.VERSION.SDK_INT >= 31) p.setBlurBehindRadius(nextBlur);
        p.alpha = nextAlpha;
        layer.setBackgroundColor(nextPercent == 0 ? Color.TRANSPARENT : next);
        try {
            if (attached) windows.updateViewLayout(layer, p);
            else windows.addView(layer, p);
            color = next;
            percent = nextPercent;
            blurRadius = nextBlur;
            windowAlpha = nextAlpha;
            attached = true;
        } catch (WindowManager.BadTokenException | SecurityException denied) { close(); }
    }

    float windowAlpha() { return attached ? windowAlpha : 0f; }

    float passiveAlpha(int layers) { return passiveAlpha(layers, 0f); }

    float passiveAlpha(int layers, float extraObscuringAlpha) {
        if (Build.VERSION.SDK_INT < 31) return 1f;
        double a = attached ? Math.min(windowAlpha, maxOpacity) : 0d;
        double b = Math.max(0d, Math.min(extraObscuringAlpha, maxOpacity));
        double base = 1d - (1d - a) * (1d - b);
        if (base <= 0d) return 1f;
        // Android combines overlapping click-through window alpha as 1 - product(1 - alpha).
        return (float)Math.max(0, 1 - Math.pow((1 - maxOpacity) / Math.max(.001, 1 - base),
                1d / Math.max(1, layers)) - .001);
    }

    void close() {
        if (attached) {
            try { windows.removeViewImmediate(layer); } catch (IllegalArgumentException removed) { }
        }
        attached = false;
        percent = 0;
        blurRadius = 0;
        windowAlpha = 0f;
    }
}
