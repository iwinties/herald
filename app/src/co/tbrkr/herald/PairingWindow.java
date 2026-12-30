package co.tbrkr.herald;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Point;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;

import static co.tbrkr.herald.PairingText.px;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.view.Display;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.TextView;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

/** Owns one pairing overlay. Its looper never calls Auth, so UI and HTTP starts can share the Auth lock. */
final class PairingWindow {
    private final Context context;
    private final WindowManager windows;
    private final HandlerThread thread = new HandlerThread("herald-pairing-window");
    private final Handler handler;
    private volatile Panel view;
    private volatile Runnable onChanged;
    boolean visible() { return view != null; }
    void setOnChanged(Runnable onChanged) { this.onChanged = onChanged; }
    private static final int BLUE = 0xff3ba3e0;
    private final Runnable clear = this::remove;

    PairingWindow(Context context) {
        if (Build.VERSION.SDK_INT >= 30) {
            DisplayManager displays = context.getSystemService(DisplayManager.class);
            Display display = displays.getDisplay(Display.DEFAULT_DISPLAY);
            context = context.createDisplayContext(display).createWindowContext(
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null);
        }
        this.context = context;
        windows = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    static String roleLabel(Context context, Auth.Role role) {
        switch (role) {
            case ADMIN: return context.getString(R.string.role_admin);
            case SENDER: return context.getString(R.string.role_sender);
            case HOUSEHOLD: return context.getString(R.string.role_household);
            case MANAGER: return context.getString(R.string.role_manager);
            default: throw new AssertionError(role);
        }
    }

    private static GradientDrawable shape(int color, int radius) {
        GradientDrawable result = new GradientDrawable();
        result.setColor(color);
        result.setCornerRadius(radius);
        return result;
    }

    private static void place(FrameLayout parent, View child, int x, int y, int w, int h) {
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(w, h, Gravity.TOP | Gravity.LEFT);
        params.leftMargin = x;
        params.topMargin = y;
        parent.addView(child, params);
    }

    private final class Panel extends FrameLayout implements Runnable {
        final FrameLayout body;
        final int sh;
        final int width;
        final String deviceName;
        final int seconds;
        TextView footer;
        View progress;
        long end;

        Panel(PairingText.Layout layout, int sh, String client, String code, String deviceName, int seconds, String fingerprint, Auth.Role role,
                Bitmap qr) {
            super(context);
            this.sh = sh;
            this.seconds = seconds;
            this.deviceName = deviceName;
            setBackgroundColor(0xA6060A12);
            int[] bounds = layout.body;
            width = layout.column;
            int full = bounds[2], height = bounds[3];
            int x = bounds[0], y = bounds[1];
            int spread = px(sh, 16), radius = px(sh, 30);
            View shadow = new View(context);
            shadow.setBackground(shape(0x8c000000, radius + spread));
            place(this, shadow, x - spread, y - spread + px(sh, 4),
                    full + 2 * spread, height + 2 * spread);
            body = new FrameLayout(context);
            GradientDrawable background = shape(0xdb161a22, radius);
            background.setStroke(1, 0xff3a404c);
            body.setBackground(background);
            place(this, body, x, y, full, height);

            boolean paired = code == null;
            int badgeSize = px(sh, 40);
            TextView badge = label(paired ? "✓" : "H", 28, Color.WHITE, Typeface.DEFAULT_BOLD);
            GradientDrawable badgeShape = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                    new int[]{BLUE, paired ? BLUE : 0xff7b5cff});
            badgeShape.setCornerRadius(px(sh, 10));
            badge.setBackground(badgeShape);
            String heading = context.getString(paired ? R.string.paired : R.string.pair_client, client);
            TextView title = fittedLabel(heading, 30, Color.WHITE, Typeface.DEFAULT_BOLD);
            title.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            TextPaint measurePaint = new TextPaint(title.getPaint());
            measurePaint.setTextSize(px(sh, 30));
            int padding = px(sh, 30);
            int badgeGap = px(sh, 12);
            int maxTitleW = Math.max(1, width - 2 * padding - badgeSize - badgeGap);
            int naturalW = (int) Math.ceil(android.text.Layout.getDesiredWidth(heading, measurePaint));
            int titleW = Math.max(1, Math.min(maxTitleW, naturalW + px(sh, 4)));

            LinearLayout header = new LinearLayout(context);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams badgeParams = new LinearLayout.LayoutParams(badgeSize, badgeSize);
            badgeParams.gravity = Gravity.CENTER_VERTICAL;
            badgeParams.rightMargin = badgeGap;
            header.addView(badge, badgeParams);
            LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(titleW, px(sh, 45));
            titleParams.gravity = Gravity.CENTER_VERTICAL;
            header.addView(title, titleParams);

            int headerY = paired ? (height - px(sh, 45)) / 2 : layout.badgeY + px(sh, 14);
            line(header, headerY, 45);
            if (paired) return;
            int subtitleY = headerY + px(sh, 45) + px(sh, 18);
            line(fittedLabel(roleLabel(context, role), 18, role == Auth.Role.MANAGER ? 0xffffd166 : 0xbfffffff, Typeface.DEFAULT_BOLD),
                    subtitleY, 30);
            line(label(context.getString(R.string.fingerprint, TlsIdentity.grouped(fingerprint)), 15, Color.WHITE, Typeface.MONOSPACE),
                    subtitleY + px(sh, 30) + px(sh, 6), 23);
            String groups = PairingText.groups(code);
            for (int i = 0; i < layout.boxes.length; i++) {
                int[] box = layout.boxes[i];
                int index = i < 3 ? i : i + 1;
                TextView digit = label(groups.substring(index, index + 1), 50, Color.WHITE,
                        Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
                GradientDrawable tile = shape(0x1affffff, px(sh, 6));
                tile.setStroke(1, 0x33ffffff);
                digit.setBackground(tile);
                place(body, digit, box[0] - bounds[0], box[1] - bounds[1], box[2], box[3]);
            }
            if (qr != null) {
                int[] square = layout.qr;
                ImageView picture = new ImageView(context);
                picture.setBackground(shape(Color.WHITE, px(sh, 6)));
                picture.setScaleType(ImageView.ScaleType.CENTER_INSIDE); // Whole modules stay sharp.
                picture.setImageBitmap(qr);
                picture.setContentDescription(context.getString(R.string.pair_qr));
                place(body, picture, square[0], square[1], square[2], square[2]);
                place(body, fittedLabel(context.getString(R.string.scan_qr), 14, 0xbfffffff, Typeface.DEFAULT),
                        square[0], square[3], square[2], px(sh, 25));
            }
            View track = new View(context);
            track.setBackgroundColor(0x1fffffff);
            line(track, layout.progressY, 4);
            progress = new View(context);
            progress.setBackgroundColor(BLUE);
            progress.setPivotX(0);
            line(progress, layout.progressY, 4);
            footer = label("", 14, 0x99ffffff, Typeface.DEFAULT);
            line(footer, layout.footerY, 25);
        }

        private void line(View view, int y, int height) {
            int padding = px(sh, 30);
            place(body, view, padding, y, width - 2 * padding, px(sh, height));
        }

        // Make room for translations without changing the fixed digit and fingerprint sizes.
        private TextView fittedLabel(String value, int fontSize, int color, Typeface face) {
            TextView text = label(value, fontSize, color, face);
            int min = Math.max(1, px(sh, 12)), max = px(sh, fontSize);
            if (max > min) {
                text.setHorizontallyScrolling(false);
                text.setAutoSizeTextTypeUniformWithConfiguration(min, max, 1, TypedValue.COMPLEX_UNIT_PX);
            }
            return text;
        }

        private TextView label(String value, int fontSize, int color, Typeface face) {
            TextView text = new TextView(context);
            text.setGravity(Gravity.CENTER);
            text.setSingleLine(true);
            text.setEllipsize(TextUtils.TruncateAt.END);
            text.setIncludeFontPadding(false);
            text.setTypeface(face);
            text.setTextColor(color);
            text.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(sh, fontSize));
            text.setText(value);
            return text;
        }

        @Override public void run() {
            long left = end - SystemClock.uptimeMillis();
            if (left <= 0 || footer == null) return;
            int remaining = (int) ((left + 999) / 1000);
            footer.setText(context.getString(R.string.expires, PairingText.remaining(remaining), deviceName));
            progress.setScaleX((float) left / (seconds * 1000L));
            handler.postAtTime(this, end - (remaining - 1) * 1000L);
        }
    }

    /** The uri is the QR code's text, or null to show the digits alone. */
    boolean showCode(String client, String code, String deviceName, int seconds, String fingerprint, Auth.Role role, String uri) {
        return show(client, code, deviceName, seconds, fingerprint, role, uri);
    }

    void showPaired(String client) { show(client, null, null, 5, null, null, null); }

    private boolean show(String client, String code, String deviceName, int seconds, String fingerprint, Auth.Role role, String uri) {
        FutureTask<Boolean> task = new FutureTask<>(() -> {
            remove();
            Point size = new Point();
            windows.getDefaultDisplay().getRealSize(size);
            PairingText.Layout layout = PairingText.layout(size.x, size.y, uri != null);
            Bitmap qr = null;
            if (uri != null) {
                try {
                    qr = SettingsActivity.renderQrBitmap(uri, layout.qr[2]);
                } catch (RuntimeException | OutOfMemoryError unavailable) { // Pairing works without the picture.
                    layout = PairingText.layout(size.x, size.y);
                }
            }
            Panel panel = new Panel(layout, size.y, client, code, deviceName, seconds, fingerprint, role, qr);
            WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                    PixelFormat.TRANSLUCENT);
            params.gravity = Gravity.TOP | Gravity.LEFT;
            if (Build.VERSION.SDK_INT >= 30) params.setFitInsetsTypes(0);
            else params.flags |= WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
            try {
                windows.addView(panel, params);
            } catch (RuntimeException e) {
                return false;
            }
            view = panel;
            panel.end = SystemClock.uptimeMillis() + seconds * 1000L;
            panel.run();
            handler.postAtTime(clear, panel.end);
            Runnable cb = onChanged;
            if (cb != null) cb.run();
            return true;
        });
        if (!handler.post(task)) return false;
        try {
            return task.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            hide();
            return false;
        } catch (ExecutionException e) {
            return false;
        }
    }

    void hide() { handler.post(this::remove); }

    private void remove() {
        handler.removeCallbacks(clear);
        if (view != null) {
            handler.removeCallbacks(view);
            windows.removeViewImmediate(view);
            view = null;
            Runnable cb = onChanged;
            if (cb != null) cb.run();
        }
    }

    void close() {
        hide();
        thread.quitSafely();
    }
}
