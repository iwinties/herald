package co.tbrkr.herald;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.TextureView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;

/**
 * Camera wall page: up to nine 16:9 cells in a grid (PLAN-20261201-camera-wall). Until a cell's first
 * live frame it shows a still: the source's Home Assistant snapshot, or the frame it showed when its
 * page last left the screen, labelled with its time like a single camera's snapshot.
 */
final class WallGrid extends FrameLayout {
    /** A cell picture taken before live video: a timestamped snapshot (expires) or a last seen frame. */
    static final class Still {
        final Bitmap bitmap;
        final long seconds;
        final boolean snapshot;
        Still(Bitmap bitmap, long seconds, boolean snapshot) {
            this.bitmap = bitmap;
            this.seconds = seconds;
            this.snapshot = snapshot;
        }
        boolean usable(long nowSeconds) { return !snapshot || CardSpec.freshPreview(seconds, nowSeconds); }
    }

    private final List<FrameLayout> cells = new ArrayList<>();
    private final List<TextureView> textures = new ArrayList<>();
    private final List<TextView> statuses = new ArrayList<>();
    private final List<ImageView> stills = new ArrayList<>();
    private final List<TextView> stamps = new ArrayList<>();
    private final List<Float> aspects = new ArrayList<>();
    private final List<Still> shown = new ArrayList<>();
    private final boolean[] playing, web, played;
    private final long[] staleAt;
    /** Each cell's latest healthy frame while it played; it covers the cell when the feed stalls or fails. */
    private final Still[] lastSeen;
    /** Each cell's pending snapshot-expiry callback; cancelled when replaced or when the grid leaves the window. */
    private final Runnable[] clears;

    static int columns(int n) { return CardFrame.wallColumns(n); }
    static int rows(int n) { return CardFrame.wallRows(n); }

    /** Each cell's WebView player, laid out at the cell's fullscreen size and scaled to the cell, so it never resizes. */
    private final View[] players;
    private View sharedWeb;
    private java.util.function.Consumer<List<double[]>> onSharedLayout;
    private int lastSharedW, lastSharedH;
    private final List<TextView> names = new ArrayList<>();
    private final int wallWidth, wallHeight, playerWidth, playerHeight;
    private final boolean labelsTop, cropMedia;
    private final List<CameraCrop> framing = new ArrayList<>();
    private final ImageView[] imagePlayers;
    private boolean full;

    void expanded(boolean expanded) {
        if (full == expanded) return;
        full = expanded;
        lastSharedW = lastSharedH = 0;
        requestLayout();
    }

    WallGrid(Context context, List<CardSpec> specs, float textSize, int screenWidth, int screenHeight) {
        this(context, specs, textSize, screenWidth, screenHeight, "show", false);
    }

    WallGrid(Context context, List<CardSpec> specs, float textSize, int screenWidth, int screenHeight,
            String wallLabels, boolean crop) {
        super(context);
        this.labelsTop = "top".equals(wallLabels);
        this.cropMedia = crop;
        boolean hideLabels = "hide".equals(wallLabels);
        players = new View[specs.size()];
        imagePlayers = new ImageView[specs.size()];
        setClipChildren(true);
        setBackgroundColor(Color.BLACK);
        playing = new boolean[specs.size()];
        played = new boolean[specs.size()];
        staleAt = new long[specs.size()];
        lastSeen = new Still[specs.size()];
        clears = new Runnable[specs.size()];
        web = new boolean[specs.size()];
        int labelPad = Math.round(textSize * .4f);
        for (CardSpec spec : specs) {
            framing.add(CameraCrop.of(spec));
            FrameLayout cell = new FrameLayout(context);
            cell.setClipChildren(true);
            cell.setBackgroundColor(0xff181818);
            TextureView texture = new TextureView(context);
            cell.addView(texture, new LayoutParams(-1, -1, Gravity.CENTER));
            ImageView still = new ImageView(context);
            still.setScaleType(crop ? ImageView.ScaleType.CENTER_CROP : ImageView.ScaleType.FIT_CENTER);
            // Opaque, so a still over a stalled feed hides its frozen (possibly half-decoded) frame entirely.
            still.setBackgroundColor(0xff181818);
            still.setVisibility(GONE);
            cell.addView(still, new LayoutParams(-1, -1, Gravity.CENTER));
            TextView stamp = new TextView(context);
            stamp.setTextColor(Color.WHITE);
            stamp.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSize * .6f);
            stamp.setSingleLine(true);
            stamp.setPadding(labelPad / 2, labelPad / 4, labelPad / 2, labelPad / 4);
            stamp.setBackgroundColor(0xcc151515);
            stamp.setVisibility(GONE);
            LayoutParams corner = new LayoutParams(-2, -2, (labelsTop ? Gravity.BOTTOM : Gravity.TOP) | Gravity.START);
            if (labelsTop) corner.bottomMargin = labelPad / 2;
            else corner.topMargin = labelPad / 2;
            corner.setMarginStart(labelPad / 2);
            cell.addView(stamp, corner);
            TextView name = new TextView(context);
            name.setText(spec.title);
            name.setTextColor(Color.WHITE);
            name.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSize * .7f);
            name.setSingleLine(true);
            name.setPadding(labelPad, labelPad / 2, labelPad, labelPad / 2);
            name.setBackgroundColor(0x99000000);
            if (hideLabels) name.setVisibility(GONE);
            cell.addView(name, new LayoutParams(-2, -2, (labelsTop ? Gravity.TOP : Gravity.BOTTOM) | Gravity.START));
            names.add(name);
            TextView status = new TextView(context);
            status.setText("Connecting…");
            status.setTextColor(Color.WHITE);
            status.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSize * .8f);
            cell.addView(status, new LayoutParams(-2, -2, Gravity.CENTER));
            addView(cell);
            cells.add(cell);
            textures.add(texture);
            statuses.add(status);
            stills.add(still);
            stamps.add(stamp);
            shown.add(null);
            aspects.add(0f);
        }
        wallWidth = Math.max(1, screenWidth);
        wallHeight = Math.max(1, screenHeight);
        int[] full = box(wallWidth, wallHeight);
        playerWidth = full[0];
        playerHeight = full[1];
    }

    boolean cropMedia() { return cropMedia; }

    /** Normalized [left, top, width, height] (0..1) inside the uniformly-scaled shared WebView for the current size. */
    List<double[]> tileFractions() {
        int gw = getWidth() > 0 ? getWidth() : wallWidth;
        int gh = getHeight() > 0 ? getHeight() : wallHeight;
        List<double[]> tiles = CardFrame.wallSharedTileFractions(cells.size(), gw, gh, wallWidth, wallHeight);
        List<double[]> result = new ArrayList<>();
        for (int i = 0; i < tiles.size(); i++) {
            double[] r = tiles.get(i);
            CameraCrop crop = framing.get(i);
            result.add(crop == null ? r : new double[]{r[0], r[1], r[2], r[3], crop.x, crop.y, full ? 0 : crop.zoom});
        }
        return result;
    }

    /** Places one shared WebView behind every cell so all-WebRTC/WHEP walls use a single browser instance. */
    void attachSharedWebView(View view, java.util.function.Consumer<List<double[]>> layoutListener) {
        sharedWeb = view;
        onSharedLayout = layoutListener;
        lastSharedW = lastSharedH = 0;
        for (int i = 0; i < cells.size(); i++) {
            web[i] = true;
            textures.get(i).setVisibility(GONE);
        }
        addView(view, 0, new LayoutParams(wallWidth, wallHeight, Gravity.TOP | Gravity.LEFT));
        requestLayout();
    }

    /** Detaches a shared WebView (on release or renderer crash) and restores opaque cell surfaces. */
    void detachSharedWebView(View view) {
        if (sharedWeb != view) return;
        sharedWeb = null;
        onSharedLayout = null;
        lastSharedW = lastSharedH = 0;
        if (view.getParent() == this) removeView(view);
        for (int i = 0; i < cells.size(); i++) cells.get(i).setBackgroundColor(0xff181818);
    }

    /** Restores cell i's TextureView visibility when a cell starts ExoPlayer after an earlier image attempt. */
    void showTexture(int i) {
        web[i] = false;
        textures.get(i).setVisibility(VISIBLE);
    }

    TextureView texture(int i) { return textures.get(i); }

    @Override protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        for (int i = 0; i < clears.length; i++) {
            if (clears[i] != null) removeCallbacks(clears[i]);
            clears[i] = null;
        }
    }

    /**
     * Puts a WebView player above the cell's texture and below its still and labels. A WebView that resizes shows its
     * old picture cropped for a frame or two, so it keeps the cell's fullscreen size; both are 16:9, and onLayout
     * scales it to the cell (PLAN-20261201-monitor-buttons T14).
     */
    void attach(int i, View player) {
        web[i] = true;
        players[i] = player;
        cells.get(i).addView(player, 1, new LayoutParams(playerWidth, playerHeight, Gravity.TOP | Gravity.LEFT));
    }

    /** Attaches a zero-decoder ImageView for an MJPEG/snapshot wall cell, filling the cell directly. */
    void attachImage(int i, ImageView player) {
        web[i] = true;
        textures.get(i).setVisibility(GONE);
        imagePlayers[i] = player;
        player.setScaleType(cropMedia ? ImageView.ScaleType.CENTER_CROP : ImageView.ScaleType.FIT_CENTER);
        cells.get(i).addView(player, 1, new LayoutParams(-1, -1, Gravity.CENTER));
    }

    /**
     * Scales each cell's labels by s about the corner or center they hang from, so a grid scaled during a resize
     * motion keeps its labels at their real size (PLAN-20261201-monitor-buttons T14); 1 restores them.
     */
    void labelScale(float s) {
        boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
        for (int i = 0; i < cells.size(); i++) {
            hang(names.get(i), s, rtl ? 1 : 0, labelsTop ? 0 : 1);
            hang(stamps.get(i), s, rtl ? 1 : 0, labelsTop ? 1 : 0);
            hang(statuses.get(i), s, .5f, .5f);
        }
    }

    static void hang(View v, float s, float px, float py) {
        v.setPivotX(v.getWidth() * px);
        v.setPivotY(v.getHeight() * py);
        v.setScaleX(s);
        v.setScaleY(s);
    }

    /** Shows a still in a cell that has no live picture yet; a newer live frame always wins. */
    void still(int i, Still picture) {
        long now = System.currentTimeMillis();
        if (picture == null || playing[i] || !picture.usable(now / 1000)) return;
        Still current = shown.get(i);
        if (current != null && current.seconds > picture.seconds && current.usable(now / 1000)) return;
        present(i, picture, now);
        if ("Connecting…".contentEquals(statuses.get(i).getText())) statuses.get(i).setVisibility(GONE);
    }

    private void present(int i, Still picture, long now) {
        shown.set(i, picture);
        ImageView view = stills.get(i);
        view.setImageBitmap(picture.bitmap);
        CardView.frameImage(view, framing.get(i), full ? 1 : 0);
        view.setVisibility(VISIBLE);
        TextView stamp = stamps.get(i);
        stamp.setText((picture.snapshot ? "Snapshot · " : "Last seen · ") + java.time.format.DateTimeFormatter
                .ofLocalizedTime(java.time.format.FormatStyle.MEDIUM).withLocale(java.util.Locale.getDefault())
                .withZone(java.time.ZoneId.systemDefault()).format(java.time.Instant.ofEpochSecond(picture.seconds)));
        stamp.setVisibility(VISIBLE);
        if (clears[i] != null) removeCallbacks(clears[i]);
        clears[i] = null;
        if (picture.snapshot) {
            long remaining = (picture.seconds + CardSpec.PREVIEW_AGE_SECONDS + 1) * 1000 - now;
            clears[i] = () -> {
                clears[i] = null;
                if (shown.get(i) != picture) return;
                if (played[i] && !playing[i]) cover(i); else clearStill(i);
            };
            postDelayed(clears[i], Math.max(0, remaining));
        }
    }

    /** Keeps a healthy frame of a playing cell (from its texture or its page player) for a later stall. */
    void lastSeen(int i, Still frame) {
        if (frame != null && playing[i]) lastSeen[i] = frame;
    }

    /** Covers a cell whose feed stalled or failed after playing: its last healthy frame, a fresher snapshot, or dark. */
    private void cover(int i) {
        long now = System.currentTimeMillis();
        Still best = lastSeen[i], current = shown.get(i);
        if (current != null && current.usable(now / 1000) && (best == null || current.seconds > best.seconds)) best = current;
        if (best != null) {
            present(i, best, now);
            return;
        }
        shown.set(i, null);
        stills.get(i).setImageDrawable(null);
        stills.get(i).setVisibility(VISIBLE);
        stamps.get(i).setVisibility(GONE);
    }

    private void clearStill(int i) {
        shown.set(i, null);
        stills.get(i).setImageDrawable(null);
        stills.get(i).setVisibility(GONE);
        stamps.get(i).setVisibility(GONE);
        if (!playing[i]) statuses.get(i).setVisibility(VISIBLE);
    }

    /** Holds a leaving page's cell on its last frame while its player closes and the page slides out. */
    void freeze(int i, Still frame) {
        stills.get(i).setImageBitmap(frame.bitmap);
        CardView.frameImage(stills.get(i), framing.get(i), full ? 1 : 0);
        stills.get(i).setVisibility(VISIBLE);
    }

    /** The cell's current live frame, scaled down, for when its page comes round again; null without one. */
    Still capture(int i, long nowSeconds) {
        TextureView texture = textures.get(i);
        if (!playing[i] || web[i] || !texture.isAvailable() || texture.getWidth() <= 0 || texture.getHeight() <= 0)
            return null;
        int width = Math.min(480, texture.getWidth());
        int height = Math.max(1, Math.round(width * (float) texture.getHeight() / texture.getWidth()));
        Bitmap frame = texture.getBitmap(width, height);
        return frame == null ? null : new Still(frame, nowSeconds, false);
    }

    /** Fits cell i's picture to its source aspect inside the 16:9 cell instead of stretching it. */
    void videoSize(int i, int width, int height, float pixelRatio) {
        if (width <= 0 || height <= 0) return;
        float aspect = width * pixelRatio / height;
        if (!Float.isFinite(aspect) || aspect <= 0 || aspects.get(i) == aspect) return;
        aspects.set(i, aspect);
        requestLayout();
    }

    void cell(int i, boolean live, String caption) {
        playing[i] = live;
        if (sharedWeb != null) cells.get(i).setBackgroundColor(live ? Color.TRANSPARENT : 0xff181818);
        if (live) {
            staleAt[i] = 0;
            played[i] = true;
            clearStill(i);
        } else {
            if (played[i]) cover(i);
            if (stamps.get(i).getVisibility() != VISIBLE && caption != null && !caption.isEmpty()
                    && !"Connecting…".equals(caption)) {
                if (staleAt[i] == 0) staleAt[i] = System.currentTimeMillis() / 1000;
                TextView stamp = stamps.get(i);
                stamp.setText("Stale · " + java.time.format.DateTimeFormatter
                        .ofLocalizedTime(java.time.format.FormatStyle.MEDIUM).withLocale(java.util.Locale.getDefault())
                        .withZone(java.time.ZoneId.systemDefault()).format(java.time.Instant.ofEpochSecond(staleAt[i])));
                stamp.setVisibility(VISIBLE);
            }
        }
        TextView status = statuses.get(i);
        status.setText(caption);
        status.setVisibility(live ? View.GONE : View.VISIBLE);
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec), height = MeasureSpec.getSize(heightSpec);
        if (sharedWeb != null && sharedWeb.getParent() == this) {
            sharedWeb.measure(MeasureSpec.makeMeasureSpec(wallWidth, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(wallHeight, MeasureSpec.EXACTLY));
        }
        int[] box = box(width, height);
        for (int i = 0; i < cells.size(); i++) {
            LayoutParams fit = (LayoutParams) textures.get(i).getLayoutParams();
            float aspect = aspects.get(i);
            if (aspect > 0) {
                CameraCrop crop = framing.get(i);
                if (crop != null) {
                    float[] rect = crop.rect(box[0], box[1], aspect, full ? 1 : 0);
                    fit.width = Math.max(1, Math.round(rect[2]));
                    fit.height = Math.max(1, Math.round(rect[3]));
                } else if (cropMedia) {
                    int w = Math.max(box[0], Math.round(box[1] * aspect));
                    fit.width = w;
                    fit.height = Math.max(box[1], Math.round(w / aspect));
                } else {
                    int w = Math.min(box[0], Math.round(box[1] * aspect));
                    fit.width = w;
                    fit.height = Math.min(box[1], Math.round(w / aspect));
                }
            } else {
                fit.width = LayoutParams.MATCH_PARENT;
                fit.height = LayoutParams.MATCH_PARENT;
            }
            cells.get(i).measure(MeasureSpec.makeMeasureSpec(box[0], MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(box[1], MeasureSpec.EXACTLY));
        }
        setMeasuredDimension(width, height);
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int width = r - l, height = b - t, n = cells.size(), cols = columns(n), rows = rows(n);
        if (sharedWeb != null && sharedWeb.getParent() == this && width > 0 && height > 0) {
            float scale = CardFrame.wallSharedScale(width, height, wallWidth, wallHeight);
            sharedWeb.layout(0, 0, wallWidth, wallHeight);
            sharedWeb.setPivotX(0);
            sharedWeb.setPivotY(0);
            sharedWeb.setScaleX(scale);
            sharedWeb.setScaleY(scale);
            if (onSharedLayout != null && (width != lastSharedW || height != lastSharedH)) {
                lastSharedW = width;
                lastSharedH = height;
                onSharedLayout.accept(tileFractions());
            }
        }
        int gap = Math.round(Math.min(width, height) * .01f);
        int[] box = box(width, height);
        int slotW = (width - gap * (cols - 1)) / cols, slotH = (height - gap * (rows - 1)) / rows;
        for (int i = 0; i < n; i++) {
            int col = i % cols, row = i / cols;
            int x = col * (slotW + gap) + (slotW - box[0]) / 2, y = row * (slotH + gap) + (slotH - box[1]) / 2;
            cells.get(i).layout(x, y, x + box[0], y + box[1]);
            CameraCrop crop = framing.get(i);
            float aspect = aspects.get(i);
            if (crop != null) {
                CardView.frameImage(stills.get(i), crop, full ? 1 : 0);
                if (imagePlayers[i] != null && imagePlayers[i].getParent() == cells.get(i))
                    CardView.frameImage(imagePlayers[i], crop, full ? 1 : 0);
                if (aspect > 0) {
                    float[] rect = crop.rect(box[0], box[1], aspect, full ? 1 : 0);
                    TextureView texture = textures.get(i);
                    texture.setTranslationX(rect[0] - texture.getLeft());
                    texture.setTranslationY(rect[1] - texture.getTop());
                }
            }
            View player = players[i];
            if (player != null && player.getParent() == cells.get(i)) {
                float scale = box[0] / (float) Math.max(1, playerWidth);
                player.setPivotX(0);
                player.setPivotY(0);
                if (crop != null && aspect > 0) {
                    float[] rect = crop.rect(box[0], box[1], aspect, full ? 1 : 0);
                    float source = Math.min(playerWidth, playerHeight * aspect);
                    scale = rect[2] / Math.max(1f, source);
                    player.setTranslationX(rect[0] - (playerWidth - source) * scale / 2);
                    player.setTranslationY(rect[1] - (playerHeight - source / aspect) * scale / 2);
                }
                player.setScaleX(scale);
                player.setScaleY(scale);
            }
        }
    }

    /** Largest 16:9 box that fits one grid slot. */
    private int[] box(int width, int height) {
        return CardFrame.wallBox(cells.size(), width, height);
    }
}
