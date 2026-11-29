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
    private int color;
    private int percent;
    private boolean attached;

    AmbientDisplay(Context context, WindowManager windows) {
        this.windows = windows;
        layer = new View(context);
        maxOpacity = Build.VERSION.SDK_INT < 31 ? 1f : context.getSystemService(
                android.hardware.input.InputManager.class).getMaximumObscuringOpacityForTouch();
    }

    void prepare(Map<String,Object> display, List<CardBoard.Entry> visible, boolean enabled,
            boolean otherLayers, boolean pairing) {
        if (!enabled) { close(); return; }
        int nextPercent = (int)display.get("tint_opacity");
        String nextColor = (String)display.get("tint_color");
        CardBoard.Entry winner = null;
        for (CardBoard.Entry card : visible) {
            if ((int)card.appearance.fields.get("backdrop_opacity") == 0) continue;
            if (winner == null || card.spec.rank() > winner.spec.rank()
                    || card.spec.rank() == winner.spec.rank() && card.order > winner.order) winner = card;
        }
        if (winner != null) {
            nextColor = (String)winner.appearance.fields.get("backdrop_color");
            nextPercent = (int)winner.appearance.fields.get("backdrop_opacity");
        }
        if (pairing) nextPercent = 0;
        if (nextPercent == 0 && visible.isEmpty() && !otherLayers) { close(); return; }
        int next = Color.parseColor(nextColor);
        if (attached && next == color && percent == nextPercent) return;
        int size = nextPercent == 0 ? 1 : WindowManager.LayoutParams.MATCH_PARENT;
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(size, size,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.LEFT;
        p.alpha = Math.min(nextPercent / 100f, maxOpacity);
        layer.setBackgroundColor(next);
        try {
            if (attached) windows.updateViewLayout(layer, p);
            else windows.addView(layer, p);
            color = next;
            percent = nextPercent;
            attached = true;
        } catch (WindowManager.BadTokenException | SecurityException denied) { close(); }
    }

    float passiveAlpha(int layers) {
        if (percent == 0 || Build.VERSION.SDK_INT < 31) return 1f;
        double tint = Math.min(percent / 100f, maxOpacity);
        // Android combines overlapping window alpha as 1 - product(1 - alpha).
        return (float)Math.max(0, 1 - Math.pow((1 - maxOpacity) / (1 - tint),
                1d / Math.max(1, layers)) - .001);
    }

    void close() {
        if (attached) {
            try { windows.removeViewImmediate(layer); } catch (IllegalArgumentException removed) { }
        }
        attached = false;
        percent = 0;
    }
}
