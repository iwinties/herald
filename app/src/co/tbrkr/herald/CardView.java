package co.tbrkr.herald;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.AbsoluteSizeSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.TextureView;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.Locale;
import java.util.Map;

final class CardView extends FrameLayout {
    private static final int[][] BUTTON_STATES = {{android.R.attr.state_selected}, {}};
    final CardSpec spec, bound;
    final boolean pill;
    final int remaining;
    String placement;
    int width;
    TextureView videoTexture;
    java.util.function.Consumer<Boolean> onExpandedChanged;
    /** Grid of a camera wall page; null otherwise (PLAN-20261201-camera-wall). */
    final WallGrid wallGrid;
    private TextView monitorHint, replyHint;
    private boolean hintVisible;
    private final boolean steadyMonitor;
    private final CameraCrop framing;
    private android.animation.ValueAnimator switchMotion;
    private FrameLayout outgoing;
    private final Runnable beginSwitch = () -> {
        if (switchMotion != null && !switchMotion.isStarted()) switchMotion.start();
    };
    private final FrameLayout still;
    private final TextView caption, pauseHint, snapshotTime;
    /** "Last seen · time" over a video feed's last healthy frame once it stalls or fails; null without video. */
    private final TextView seenTime;
    /** "Backup view" in a corner of a feed that switched to its backup (PLAN-20261209 T05); null without video. */
    private final TextView backupBadge;
    private boolean backupShown;
    private Bitmap lastSeen;
    private long lastSeenAt;
    private long staleAt;
    private boolean showingLastSeen, feedPlaying;
    private final Runnable expirePreview = this::expirePreview;
    private final View backHint;
    private final LinearLayout buttons, copy, column, headerView;
    private final boolean emptyPhotoHeaderView, buttonsOnly;
    private final java.util.List<TextView> buttonCells = new java.util.ArrayList<>();
    private final java.util.List<Runnable> fontUpdates = new java.util.ArrayList<>();
    /** Texts with a clock or countdown (LiveText), and the title cells of a departure board. */
    private final java.util.List<LiveLabel> liveLabels = new java.util.ArrayList<>();
    private final java.util.List<TextView> liveCells = new java.util.ArrayList<>();
    private int cellsClock, cellsRemaining;
    private final CardBoard.Entry entry;
    private final String displayTitle;
    private final Runnable liveTick = this::tickLive;
    private final Runnable clearPressed = this::clearPressMark;
    private TextView pressedCell;
    private CharSequence pressedDescription;
    private final CameraControls cameraControls;
    private int selected;
    private boolean canSelect;
    private final Runnable imageShown;
    private boolean imagePending;
    private final ImageView picture;
    private android.graphics.drawable.Animatable animatedPicture;
    private boolean animationPaused;
    private final FrameLayout media;
    private boolean full;
    private final String compactPlacement;
    private final int maxCompactWidth;
    private int compactWidth;
    final boolean cameraCard;
    private final boolean hasDismiss;
    private final boolean headerHidden, overlayHeader, briefHeader, overlayButtons, compactIcons, persistentIcons, floatingHint, cropMedia, sideImage, sideImageRight;
    /** Where compact icon buttons sit: bottom_end, bottom_start or top_end (camera_icon_buttons). */
    private final String iconCorner;
    private final boolean exposedIcons;
    private final String focusRing;
    private final Map<String, Object> cardStyle;
    private android.animation.ValueAnimator buttonFocusAnim;
    private TextView buttonFocusTarget;
    private final int basePad, sideThumb;
    private final LinearLayout sideRow;
    private final View progressBar;
    private final long progressTotalMs, progressDeadline;
    private android.animation.ValueAnimator progressMotion;
    private boolean briefDismissed;
    private final Runnable hideBrief = this::hideBriefHeader;
    private boolean controlsVisible = true;
    private final View live;
    Runnable onGeometryChanged;
    private int compactMediaHeight;
    private boolean mediaResized;
    private final int screenHeight;
    private final View placeholder;
    private final View bar;
    final int[] insets;
    final View decoration;
    final String layout;
    private final SurfacePattern shape = new SurfacePattern();
    private final GradientDrawable stroke = new GradientDrawable();
    private final String corner, surfaceMode;
    private final int textColor;
    final boolean edgeGlowOnly;
    private final Paint frostSheenPaint, frostRimPaint, bracketPaint;
    private final int[] frostSheenColors;
    private final float bracketStroke;
    private float frameRadius;
    private int hudFocusWidth, hudFocusColor;
    private float hudFocusRim;
    private final Paint hudFocusPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int lastFrostW, lastFrostH;
    private float presentedFull = -1, attentionGlow;
    private final int screenWidth;
    /** The WebView player, laid out once at the screen's size and fitted by transform, so it never resizes. */
    private View webVideo;
    /** The zero-decoder ImageView player for MJPEG/snapshot feeds. */
    private ImageView imageVideo;
    /** Opt-in sandboxed web / Lovelace widget page for spec.web cards; null otherwise. */
    private WebPage webPage;
    private TextView webNote;
    /** A resize motion drawn over the compact layout (PLAN-20261201-monitor-buttons T14): fraction and window scale. */
    private boolean morphing;
    private float morphFraction, morphSx = 1, morphSy = 1;
    private float videoAspect;
    TextureView wallTexture(int i) { return wallGrid.texture(i); }

    void wallCell(int i, boolean playing, String caption) { if (wallGrid != null) wallGrid.cell(i, playing, caption); }

    void wallLastSeen(int i, WallGrid.Still frame) { if (wallGrid != null) wallGrid.lastSeen(i, frame); }

    /** Cell i's live texture frame, scaled down; null for a page player or before a frame. */
    WallGrid.Still wallCapture(int i) { return wallGrid == null ? null : wallGrid.capture(i, System.currentTimeMillis() / 1000); }

    void wallVideoSize(int i, int width, int height, float pixelRatio) { if (wallGrid != null) wallGrid.videoSize(i, width, height, pixelRatio); }

    void wallAttach(int i, View player) { if (wallGrid != null) wallGrid.attach(i, player); }

    void wallAttachImage(int i, ImageView player) { if (wallGrid != null) wallGrid.attachImage(i, player); }

    void wallShowTexture(int i) { if (wallGrid != null) wallGrid.showTexture(i); }

    /**
     * A WebView player above the texture and below the still (PLAN-20261201-webrtc-via-ha). It keeps the screen's
     * size and is scaled to the media like the texture: a WebView that resizes shows its old picture cropped to the
     * new size for a frame or two, which a resize motion then magnifies (PLAN-20261201-monitor-buttons T14).
     */
    void addVideoView(View view) {
        webVideo = view;
        media.addView(view, Math.max(0, media.indexOfChild(still)),
                new LayoutParams(screenWidth, screenHeight, Gravity.TOP | Gravity.LEFT));
    }

    /** Zero-decoder ImageView for MJPEG and snapshot streams; fitted by fitVideo() once size is known. */
    void addImageVideoView(ImageView view) {
        if (imageVideo != null && imageVideo.getParent() == media) media.removeView(imageVideo);
        imageVideo = view;
        view.setScaleType(cropMedia ? ImageView.ScaleType.CENTER_CROP : ImageView.ScaleType.FIT_CENTER);
        media.addView(view, Math.max(0, media.indexOfChild(still)), new LayoutParams(-1, -1));
    }

    boolean isExpanded() { return full; }

    /** Replaces videoTexture with a fresh SurfaceTexture/BufferQueue before software/muted decoder retries. */
    TextureView replaceVideoTexture() {
        if (videoTexture == null) return null;
        TextureView old = videoTexture;
        TextureView fresh = new TextureView(getContext());
        fresh.setPivotX(0);
        fresh.setPivotY(0);
        android.view.ViewGroup.LayoutParams lp = old.getLayoutParams();
        int idx = media.indexOfChild(old);
        if (idx >= 0) {
            media.removeViewAt(idx);
            media.addView(fresh, idx, lp == null ? new LayoutParams(-1, -1) : lp);
        } else {
            media.addView(fresh, 0, lp == null ? new LayoutParams(-1, -1) : lp);
        }
        videoTexture = fresh;
        requestLayout();
        return fresh;
    }

    void videoSize(int width, int height, float pixelRatio) {
        if (width <= 0 || height <= 0 || videoTexture == null) return;
        float aspect = width * pixelRatio / height;
        if (!Float.isFinite(aspect) || aspect <= 0) return;
        videoAspect = aspect;
        fitCamera(aspect);
        // Keep the decoder texture (and any MJPEG ImageView) at a stable source-sized box while its viewport changes.
        LayoutParams fixed = new LayoutParams(width,height,Gravity.TOP | Gravity.LEFT);
        videoTexture.setPivotX(0);
        videoTexture.setPivotY(0);
        videoTexture.setLayoutParams(fixed);
        if (imageVideo != null && imageVideo.getParent() == media) {
            imageVideo.setScaleType(ImageView.ScaleType.FIT_XY);
            imageVideo.setPivotX(0);
            imageVideo.setPivotY(0);
            imageVideo.setLayoutParams(new LayoutParams(width, height, Gravity.TOP | Gravity.LEFT));
        }
    }
    private void fitCamera(float aspect) {
        // A timestamped 4:3 still followed by a 16:9 stream must not move the controls.
        if (steadyMonitor || framing != null || spec.previewTimestamp > 0) return;
        int[] size = CardFrame.cameraSize(maxCompactWidth, screenHeight, aspect);
        if (compactWidth == size[0] && compactMediaHeight == size[1]) return;
        compactWidth = size[0];
        compactMediaHeight = size[1];
        if (!full) width = compactWidth;
        media.getLayoutParams().height = compactMediaHeight;
        mediaResized = true;
        requestLayout();
        if (onGeometryChanged != null) onGeometryChanged.run();
    }

    /** Clears View.mMeasureCache on the media container chain when async media resized the card before render(). */
    void prepareMeasure() {
        if (!mediaResized) return;
        mediaResized = false;
        forceLayout();
        column.forceLayout();
        if (sideRow != null) sideRow.forceLayout();
        media.forceLayout();
    }

    void presentation(float fullscreen) {
        if (presentedFull == fullscreen) return;
        presentedFull = fullscreen;
        requestLayout();
        decoration.invalidate();
    }
    void attentionGlow(float value) { attentionGlow = value; decoration.invalidate(); }

    CardView(Context context, CardBoard.Entry e, int sw, int sh, String categoryName, ImageStore images, Runnable imageShown) {
        this(context, e, e.appearance.fields, sw, sh, categoryName, images, imageShown, false, 0);
    }

    /** style: the entry's own, or that one without a face for a floating page. */
    CardView(Context context, CardBoard.Entry e, Map<String, Object> style, int sw, int sh, String categoryName,
            ImageStore images, Runnable imageShown, boolean glance, int remaining) {
        super(context);
        this.imageShown = imageShown;
        screenHeight = sh;
        screenWidth = sw;
        entry = e;
        bound = e.spec;
        this.pill = glance;
        this.remaining = remaining;
        spec = pill ? bound.pill() : bound;
        displayTitle = remaining == 0 ? spec.title : "+" + remaining + "  " + spec.title;
        framing = CameraCrop.of(spec);
        steadyMonitor = e.monitor != null && (e.monitor.streams.size() > 1 || e.spec.wall != null);
        hasDismiss = spec.buttons.stream().anyMatch(button -> "dismiss".equals(button.get("action")));
        cameraCard = spec.video != null || spec.wall != null || (!spec.phoneReply && spec.image != null
                && spec.buttons.stream().anyMatch(button -> "expand".equals(button.get("action"))));
        Map<String, Object> s = LookMotif.applyStyleSync(style);
        cardStyle = s;
        placement = (String) s.get("placement");
        boolean startsFullscreen = "fullscreen".equals(placement);
        if (startsFullscreen) placement = "top_right";
        String size = (String) s.get("size");
        boolean requiresCard = spec.requiresCardLayout();
        layout = pill ? "pill" : requiresCard || remaining > 0 ? "card" : (String) s.get("layout");
        edgeGlowOnly = "edge_glow".equals(layout);
        if ("strip".equals(layout)) {
            placement = placement.startsWith("bottom") ? "bottom" : "top";
        }
        compactPlacement = placement;
        width = "strip".equals(layout) || ("full".equals(size) && !startsFullscreen) ? sw : Math.round(sw * (size.equals("small") ? .24f : size.equals("large") ? .44f : .32f));
        int exact = LookFields.cardWidth(s.get("width"), layout, startsFullscreen, sw);
        if (exact > 0) width = exact;
        maxCompactWidth = width;
        compactWidth = width;
        compactMediaHeight = Math.min(sh / 2, width * 9 / 16);
        if (spec.wall != null) {
            int n = spec.wall.size();
            compactMediaHeight = Math.min(sh / 2, Math.round(width * CardFrame.wallRows(n) * 9f / (CardFrame.wallColumns(n) * 16f)));
        }
        int accent = Color.parseColor((String) s.get("accent"));
        int baseRgb = Color.parseColor((String) s.get("background")) & 0xffffff;
        int opacityPct = (int) s.get("opacity");
        String surface = (String) s.get("surface");
        surfaceMode = surface;
        String blur = (String) s.get("blur");
        int[] fillColors = SurfaceStyle.fillColors(baseRgb, opacityPct, SurfaceStyle.over(baseRgb, accent, accent >>> 24),
                surface, blur, false);
        fillColors = SurfaceStyle.withStops(fillColors, s.get("gradient_stops"));
        int bg = fillColors[fillColors.length / 2];
        corner = SurfaceStyle.cardCorner((String) s.get("corner"), requiresCard);
        textColor = color(s, "text_color");
        String borderStyle = (String) s.get("border");
        int border = "none".equals(borderStyle) ? 0 : Math.max(1, Math.round(sh *
                ("thin".equals(borderStyle) ? .001f : "medium".equals(borderStyle) ? .002f : .0035f)));
        boolean hasSurface = !"text".equals(layout) && !edgeGlowOnly;
        // Long labels can extend into the illustration on the right.
        String illustration = (String)s.get("background_effect");
        boolean glassCaption = hasSurface && GlassLight.supports(illustration);
        boolean shadeText = hasSurface && ("landscape".equals(illustration) || "orbit".equals(illustration)
                || "equalizer".equals(illustration) || "weave".equals(illustration)
                || "aurora_glass".equals(illustration) || glassCaption);
        frostSheenColors = hasSurface && !LookMotif.isActive(s) ? SurfaceStyle.frostSheen(baseRgb, opacityPct, blur) : null;
        if (frostSheenColors != null) {
            frostSheenPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            frostRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            frostRimPaint.setStyle(Paint.Style.STROKE);
            frostRimPaint.setStrokeWidth(Math.max(1f, sh * .0015f));
            frostRimPaint.setColor(SurfaceStyle.frostRim(baseRgb, opacityPct, blur));
        } else {
            frostSheenPaint = null;
            frostRimPaint = null;
        }
        if (hasSurface && "brackets".equals(s.get("frame_accent"))) {
            bracketStroke = Math.max(2f, sh * .0030f);
            bracketPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            bracketPaint.setStyle(Paint.Style.STROKE);
            bracketPaint.setStrokeCap(Paint.Cap.SQUARE);
            bracketPaint.setStrokeWidth(bracketStroke);
            bracketPaint.setColor(border > 0 ? color(s, "border_color") : accent);
        } else {
            bracketStroke = 0f;
            bracketPaint = null;
        }
        DropShadow shadow = new DropShadow((String) s.get("shadow"), sh);
        int glow = "none".equals(s.get("glow")) ? 0 : Math.max(4, Math.round(.014f * sh));
        int glowColor = "border".equals(s.get("glow")) ? color(s, "border_color") : accent;
        int halo = "glow".equals(s.get("attention_animation")) ? Math.max(4, Math.round(.016f * sh)) : 0;
        insets = edgeGlowOnly ? new int[]{0, 0, 0, 0} : CardFrame.insets(shadow.reach, shadow.offset, Math.max(glow, halo));
        decoration = new View(context) {
            @Override protected void onDraw(Canvas canvas) {
                if (edgeGlowOnly || presentedFull == 1 || (presentedFull < 0 && full)) return;
                int left = insets[0], top = insets[1];
                int right = getWidth() - insets[2], bottom = getHeight() - insets[3];
                int dw = right - left, dh = bottom - top;
                if (presentedFull > 0 && presentedFull < 1) {
                    float compactRadius = "pill".equals(corner) ? Math.min(compactWidth,compactMediaHeight)/2f
                            : Math.round(sh * ("small".equals(corner) ? .012f : "medium".equals(corner) ? .02f
                            : "large".equals(corner) ? .03f : 0f));
                    shadow.drawMoving(canvas,left,top,dw,dh,compactRadius);
                } else shadow.draw(canvas, left, top, dw, dh, frameRadius);
                if (attentionGlow > 0 && halo > 0) {
                    shadow.drawGlow(canvas, left, top, dw, dh, frameRadius, halo,
                            Style.scaleAlpha((Math.round(165 * attentionGlow) << 24) | (accent & 0xffffff), accent >>> 24));
                }
                if (glow > 0) {
                    shadow.drawGlow(canvas, left, top, dw, dh, frameRadius, glow,
                            Style.scaleAlpha((0x88 << 24) | (glowColor & 0xffffff), glowColor >>> 24));
                }
            }
        };
        if (hasSurface) {
            boolean motifActive = LookMotif.isActive(s);
            applyFill(shape, fillColors, surface, width, sh * .28f);
            shape.configureCard(s, sh, accent, baseRgb, Math.round(255 * opacityPct / 100f));
            if (border > 0 && !motifActive) {
                stroke.setColor(Color.TRANSPARENT);
                stroke.setStroke(border, color(s, "border_color"));
                setForeground(stroke);
            }
            setBackground(shape);
            setClipToOutline(!motifActive);
        } else if (edgeGlowOnly) {
            setVisibility(INVISIBLE);
            decoration.setVisibility(INVISIBLE);
        }

        column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        copy = new LinearLayout(context);
        copy.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(.018f * sh);
        basePad = pad;
        String padScale = (String) s.get("padding");
        int copyPad = Math.round((("compact".equals(padScale) ? .010f : "roomy".equals(padScale) ? .026f : .018f)) * sh);
        int copyY = cameraCard ? copyPad / 2 : copyPad;
        copy.setPadding(copyPad, copyY, copyPad, copyY);
        String headerMode = cameraCard ? (String) s.get("camera_header") : "bar";
        cropMedia = "crop".equals(s.get("media_fit"));
        boolean centered = "center".equals(s.get("text_align"));
        int maxLines = (int) s.get("max_lines");
        String imagePos = (String) s.get("image_position");
        boolean photoCard = !cameraCard && spec.image != null;
        boolean emptyPhotoTitle = photoCard && displayTitle.trim().isEmpty();
        boolean photoOnly = emptyPhotoTitle && spec.message.trim().isEmpty() && spec.metrics.isEmpty();
        sideImage = photoCard && !(photoOnly && spec.buttons.isEmpty())
                && !"strip".equals(layout) && !"pill".equals(layout)
                && ("left".equals(imagePos) || "right".equals(imagePos));
        sideImageRight = sideImage && "right".equals(imagePos);
        sideThumb = sideImage ? Math.max(1, Math.round(compactWidth * .24f)) : 0;
        sideRow = sideImage ? new LinearLayout(context) : null;
        if (centered) copy.setGravity(Gravity.CENTER_HORIZONTAL);
        float title = Typography.baseSize(s, "title", sh);
        float body = Typography.baseSize(s, "body", sh);
        boolean single = "strip".equals(layout) || "pill".equals(layout);
        boolean ticker = "ticker".equals(s.get("text_animation"));
        String liveMode = (String) s.get("live_badge");
        live = spec.video == null || "none".equals(headerMode) ? null
                : makeLiveBadge(liveMode, s.get("live_badge_color"), body * .8f, pad);
        // A camera header over the video keeps its icon beside a centered title (PLAN-20261209 T02).
        boolean overlayCopy = cameraCard && ("overlay".equals(headerMode) || "brief".equals(headerMode));
        boolean stackedCenteredHeader = centered && !single && !ticker && live == null && !overlayCopy;
        LinearLayout header = new LinearLayout(context);
        headerView = header;
        header.setOrientation(stackedCenteredHeader ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        header.setGravity(centered ? Gravity.CENTER : Gravity.CENTER_VERTICAL);
        String icon = (String) s.get("icon");
        String accentStyle = (String) s.get("accent_style");
        // Keep the band and medallion in the measured header. A percentage of the
        // full card height shifts them as soon as a message wraps or actions change.
        boolean plainHeader = !single && !ticker && !cameraCard && !sideImage && !displayTitle.isEmpty();
        if (LookMotif.isActive(s) && !single && !ticker && !cameraCard && !sideImage && !"text".equals(layout)) {
            int[] inset = LookMotif.cardInsets(LookMotif.motifOf(s), compactWidth, copyPad, copyY, 1);
            copy.setPadding(inset[0], inset[1], inset[2], copyY);
        }
        boolean satsuma = plainHeader && "satsuma".equals(LookMotif.motifOf(s));
        boolean cobalt = plainHeader && "cobalt".equals(LookMotif.motifOf(s));
        LookMotif.SecondPalette headerPalette = satsuma || cobalt ? LookMotif.resolvePalette(s, accent, false) : null;
        boolean badge = headerPalette != null || "badge".equals(accentStyle);
        int discColor = headerPalette == null ? accent
                : 0xff000000 | (satsuma ? headerPalette.onA : headerPalette.accent);
        int titleInk = color(s, "title_color");
        if (satsuma) {
            titleInk = 0xff000000 | LookMotif.legible(headerPalette.accent, titleInk, 4.5);
            int radius = Math.round(sh * .022f);
            GradientDrawable band = new GradientDrawable();
            band.setColor(Style.scaleAlpha(0xff000000 | headerPalette.accent, Math.round(255 * opacityPct / 100f)));
            band.setCornerRadii(new float[]{radius,radius,radius,radius,0,0,0,0});
            header.setBackground(band);
            header.setPadding(copyPad, copyY / 2, copyPad, copyY / 2);
        }
        int titlePx = Math.round(title);
        boolean messageOnly = (ticker || "strip".equals(layout)) && displayTitle.trim().isEmpty();
        boolean dot = "dot".equals(accentStyle);
        Object glyphColor = s.get("icon_color");
        if (headerPalette != null) {
            int preferred = LookMotif.parseRgb(glyphColor, satsuma ? headerPalette.accent : headerPalette.bg);
            if (cobalt && preferred == headerPalette.accent) preferred = headerPalette.bg;
            glyphColor = LookMotif.rgbHex(LookMotif.legible(discColor, preferred, 3.0));
        }
        boolean railIcon = "sidecar".equals(LookMotif.motifOf(s)) && !single && !ticker && !cameraCard
                && !sideImage && hasSurface && !photoOnly && !dot;
        int rail = railIcon ? Math.round(LookMotif.sidecarWidth(compactWidth)) : 0;
        int glyphPx = railIcon ? Math.round(.56f * rail) : titlePx;
        if (railIcon) glyphColor = LookMotif.rgbHex(LookMotif.resolvePalette(s, accent, false).onA);
        View glyph = dot ? new View(context)
                : IconViews.styled(context, icon, glyphPx, badge ? Color.WHITE : accent, glyphColor, images);
        if (railIcon && glyph != null) {
            LayoutParams railParams = new LayoutParams(glyphPx, glyphPx, Gravity.LEFT | Gravity.CENTER_VERTICAL);
            railParams.leftMargin = (rail - glyphPx) / 2;
            addView(glyph, railParams);
            glyph = null;
        }
        int textInset = 0;
        if (glyph != null && !messageOnly && !emptyPhotoTitle) {
            int side = dot ? Math.round(.3f * title) : titlePx;
            if (dot) glyph.setBackground(circle(accent));
            if (badge && !dot) {
                side = Math.round((headerPalette == null ? 1.4f : cobalt ? 1.94f : 1.68f) * title);
                if (!icon.startsWith("emoji:")) {
                    FrameLayout disc = new FrameLayout(context);
                    disc.setBackground(circle(discColor));
                    disc.addView(glyph, new LayoutParams(titlePx, titlePx, Gravity.CENTER));
                    glyph = disc;
                }
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(side, side);
            if (stackedCenteredHeader) lp.bottomMargin = Math.max(4, copyPad / 2);
            else if (cobalt) lp.leftMargin = pad / 2;
            else lp.rightMargin = pad / 2;
            header.addView(glyph, lp);
            if (plainHeader && !centered && headerPalette == null) textInset = side + lp.rightMargin;
        }
        LinearLayout lines = new LinearLayout(context);
        lines.setOrientation(LinearLayout.VERTICAL);
        if (centered) lines.setGravity(Gravity.CENTER_HORIZONTAL);
        boolean trailingDisc = cobalt && !stackedCenteredHeader && glyph != null;
        header.addView(lines, trailingDisc ? 0 : -1, live == null && !trailingDisc
                ? new LinearLayout.LayoutParams(-2,-2) : new LinearLayout.LayoutParams(0,-2,1));
        if (live != null) {
            live.setVisibility(INVISIBLE);
            live.setPaddingRelative(pad/2, 0, 0, 0);
            header.addView(live);
        }
        if (!messageOnly && !photoOnly && "category".equals(s.get("label"))) {
            TextView category = label(categoryName.toUpperCase(Locale.ROOT), body * .7f, false);
            if (satsuma) category.setTextColor(titleInk);
            category.setLetterSpacing(.12f);
            category.setAlpha(.9f);
            if (centered) category.setGravity(Gravity.CENTER_HORIZONTAL);
            lines.addView(category);
        }
        boolean bold = "bold".equals(s.get("title_weight"));
        Typography headingType = new Typography(s, "title", bold);
        Typography messageType = new Typography(s, "body", false);
        if (ticker) {
            lines.setLayoutParams(new LinearLayout.LayoutParams(0,-2,1));
            TextView fixed = label(new TextView(context), displayTitle, title, headingType);
            fixed.setTextColor(color(s,"title_color"));
            fixed.setSingleLine(true);
            fixed.setEllipsize(TextUtils.TruncateAt.END);
            live(fixed, displayTitle, 1);
            LinearLayout tickerRow = new LinearLayout(context) {
                @Override protected void onMeasure(int widthSpec, int heightSpec) {
                    int limit = Math.round(.35f*MeasureSpec.getSize(widthSpec));
                    if (fixed.getMaxWidth() != limit) fixed.setMaxWidth(limit);
                    super.onMeasure(widthSpec,heightSpec);
                }
            };
            tickerRow.setGravity(Gravity.CENTER_VERTICAL);
            if (!messageOnly && !spec.message.isEmpty()) {
                LinearLayout.LayoutParams heading = new LinearLayout.LayoutParams(-2,-2);
                heading.setMarginEnd(pad);
                tickerRow.addView(fixed,heading);
            }
            boolean titleOnly = spec.message.isEmpty();
            Typography scrolling = titleOnly ? headingType : messageType;
            TickerText message = new TickerText(context, (String)s.get("ticker_speed"), scrolling.custom);
            message.setText(titleOnly ? displayTitle : spec.message);
            if (scrolling.custom) {
                applyFace(message, scrolling);
                message.setTextSize(TypedValue.COMPLEX_UNIT_PX, scrolling.size(titleOnly ? title : body));
            } else message.setTextSize(TypedValue.COMPLEX_UNIT_PX, body);
            message.setTextColor(textColor);
            live(message, titleOnly ? displayTitle : spec.message, 1);
            tickerRow.addView(message,new LinearLayout.LayoutParams(0,-2,1));
            lines.addView(tickerRow,new LinearLayout.LayoutParams(-1,-2));
        } else if (single) {
            TextView line = label(new TextView(context), "", body, messageType);
            boolean titleFace = headingType.custom || messageType.custom;
            Typeface[] face = {titleFace ? Fonts.face(headingType.font, headingType.weight) : null};
            java.util.function.Function<java.util.function.UnaryOperator<String>, CharSequence> words = fill -> {
                SpannableStringBuilder value = new SpannableStringBuilder(fill.apply(displayTitle));
                int end = value.length();
                if (end > 0) {
                    value.setSpan(new AbsoluteSizeSpan(Math.round(headingType.size(title))), 0, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    value.setSpan(new ForegroundColorSpan(color(s, "title_color")), 0, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    if (titleFace) value.setSpan(new Glyph(face[0]), 0, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    else if (bold) value.setSpan(new StyleSpan(Typeface.BOLD), 0, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    if (!spec.message.isEmpty()) value.append("pill".equals(layout) ? " · " : "  ");
                }
                return value.append(fill.apply(spec.message));
            };
            if (titleFace && !displayTitle.isEmpty() && headingType.watchFont()) fontUpdates.add(() -> {
                Typeface ready = Fonts.face(headingType.font, headingType.weight);
                if (ready.equals(face[0])) return;
                face[0] = ready;
                line.setText(words.apply(text -> text));
            });
            line.setText(words.apply(text -> text));
            if (live(displayTitle) || live(spec.message)) liveLabels.add(new LiveLabel(line, 1, words));
            line.setSingleLine();
            line.setEllipsize(TextUtils.TruncateAt.END);
            if (centered) line.setGravity(Gravity.CENTER_HORIZONTAL);
            lines.addView(line);
        } else if (!displayTitle.isEmpty() && !emptyPhotoTitle) {
            // Use the ordinary wrapping title if the board cannot fit every letter.
            boolean board = "departures".equals(LookMotif.motifOf(s)) && plainHeader && hasSurface;
            boolean liveTitle = board && live(displayTitle);
            String wideClock = liveTitle ? LiveText.wideClock(clock(), "0") : "";
            String wideRemaining = liveTitle ? LiveText.wideRemaining(secondsLeft(), "0") : "";
            String flapTitle = liveTitle ? LiveText.render(displayTitle, wideClock, wideRemaining) : displayTitle;
            int titleRoom = compactWidth - copy.getPaddingLeft() - copy.getPaddingRight() - textInset;
            int pitch = board && !flapTitle.isEmpty() ? titleRoom / flapTitle.length() : 0;
            if (board && pitch >= 14 && flapTitle.matches("[ -~]{1,18}")) {
                LinearLayout flapRow = new LinearLayout(context);
                flapRow.setOrientation(LinearLayout.HORIZONTAL);
                flapRow.setGravity(Gravity.CENTER_VERTICAL);
                cellsClock = wideClock.length();
                cellsRemaining = wideRemaining.length();
                String up = flapTitle.toUpperCase(Locale.ROOT);
                int titleCol = color(s, "title_color");
                int cellGap = Math.max(2, Math.round(title * .09f));
                int cellWidth = Math.min(pitch - cellGap, Math.round(title * .92f));
                int cellPadV = Math.max(2, Math.round(title * .10f));
                for (int ci = 0; ci < up.length(); ci++) {
                    char ch = up.charAt(ci);
                    if (ch == ' ' && !liveTitle) {
                        View sp = new View(context);
                        flapRow.addView(sp, new LinearLayout.LayoutParams(Math.min(pitch, Math.max(5, Math.round(title * .32f))), 1));
                        continue;
                    }
                    TextView cell = new TextView(context);
                    cell.setText(String.valueOf(ch));
                    cell.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                    cell.setTextSize(TypedValue.COMPLEX_UNIT_PX, Math.min(title * .92f, cellWidth));
                    cell.setTextColor(titleCol);
                    cell.setGravity(Gravity.CENTER);
                    cell.setPadding(0, cellPadV, 0, cellPadV);
                    GradientDrawable cellBg = new GradientDrawable();
                    cellBg.setColor(0xFF14181E);
                    cellBg.setStroke(Math.max(1, Math.round(sh * .001f)), 0x44FFFFFF);
                    cellBg.setCornerRadius(Math.max(2f, sh * .003f));
                    cell.setBackground(cellBg);
                    if (liveTitle) liveCells.add(cell);
                    LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(cellWidth, LinearLayout.LayoutParams.WRAP_CONTENT);
                    clp.rightMargin = cellGap;
                    flapRow.addView(cell, clp);
                }
                lines.addView(flapRow);
            } else {
                TextView heading = label(glassCaption ? GlassLight.caption(context, baseRgb) : new TextView(context),
                        displayTitle, title, headingType);
                if (headingType.custom) {
                    heading.setMaxLines(2);
                    heading.setEllipsize(TextUtils.TruncateAt.END);
                }
                if (steadyMonitor) {
                    heading.setSingleLine();
                    heading.setEllipsize(TextUtils.TruncateAt.END);
                }
                heading.setTextColor(titleInk);
                if (shadeText) heading.setShadowLayer(title * .1f, 0, 0, 0xff000000 | baseRgb);
                if (centered) heading.setGravity(Gravity.CENTER_HORIZONTAL);
                live(heading, displayTitle, steadyMonitor ? 1 : headingType.custom ? 2 : 0);
                lines.addView(heading);
            }
        }
        boolean emptyCameraHeader = cameraCard && (glyph == null || messageOnly)
                && (messageOnly || !"category".equals(s.get("label")))
                && displayTitle.trim().isEmpty() && spec.message.trim().isEmpty() && spec.from.trim().isEmpty()
                && live == null && e.monitor == null;
        boolean emptyWebHeader = CardFrame.shouldHideWebHeader(
                spec.web != null, messageOnly, s.get("label"),
                displayTitle, spec.message, spec.from, !spec.metrics.isEmpty());
        // The text area then holds nothing but the buttons, and goes below the page.
        buttonsOnly = emptyWebHeader && !spec.buttons.isEmpty();
        emptyPhotoHeaderView = photoCard && (glyph == null || messageOnly || emptyPhotoTitle)
                && lines.getChildCount() == 0 && live == null && e.monitor == null;
        if (emptyPhotoHeaderView || buttonsOnly) header.setVisibility(GONE);
        boolean suppressCompanionFrom = emptyPhotoTitle && spec.phoneReply && "Herald Companion".equals(spec.from);
        boolean hasFrom = !single && !spec.from.isEmpty() && !suppressCompanionFrom;
        boolean emptyPhotoCopy = photoOnly && emptyPhotoHeaderView && !hasFrom && spec.buttons.isEmpty();
        headerHidden = (cameraCard && ("none".equals(headerMode) || emptyCameraHeader))
                || emptyWebHeader && !buttonsOnly || emptyPhotoCopy;
        briefHeader = cameraCard && "brief".equals(headerMode) && !headerHidden;
        overlayHeader = cameraCard && ("overlay".equals(headerMode) || briefHeader) && !headerHidden;
        floatingHint = (headerHidden || briefHeader) && e.monitor != null;
        if (e.monitor != null && !floatingHint) {
            int count = e.monitor.streams.size();
            monitorHint = label(count > 1 ? "‹  " + (e.streamIndex + 1) + " / " + count + "  ›    ↓ Actions"
                    : "↓ Actions", body * .8f, false);
            monitorHint.setAlpha(0);
            monitorHint.setVisibility(INVISIBLE);
            lines.addView(monitorHint);
        }
        if (satsuma) {
            copy.setClipToPadding(false);
            LinearLayout.LayoutParams ribbon = new LinearLayout.LayoutParams(-1, -2);
            ribbon.setMargins(-copyPad, -copyY, -copyPad, copyY / 2);
            copy.addView(header, ribbon);
        } else copy.addView(header);
        if (!single && !ticker && !spec.message.isEmpty()) {
            TextView msg = label(glassCaption ? GlassLight.caption(context, baseRgb) : new TextView(context),
                    spec.message, body, messageType);
            if (shadeText) msg.setShadowLayer(body * .1f, 0, 0, 0xff000000 | baseRgb);
            if (maxLines > 0) {
                msg.setMaxLines(maxLines);
                msg.setEllipsize(TextUtils.TruncateAt.END);
            }
            if (centered) msg.setGravity(Gravity.CENTER_HORIZONTAL);
            live(msg, spec.message, maxLines);
            if (!displayTitle.isEmpty() && !satsuma) msg.setPadding(textInset, Math.round(body * .16f), 0, 0);
            copy.addView(msg);
        }
        if (hasFrom) {
            TextView from = label(new TextView(context), "From " + spec.from, body * .82f, messageType);
            from.setPadding(textInset, Math.round(body * .2f), 0, 0);
            from.setAlpha(.86f);
            if (centered) from.setGravity(Gravity.CENTER_HORIZONTAL);
            copy.addView(from);
        }
        if (!single && !spec.metrics.isEmpty()) {
            LinearLayout metricsBox = new LinearLayout(context);
            metricsBox.setOrientation(LinearLayout.VERTICAL);
            int rowGap = Math.max(4, Math.round(pad * .45f));
            int barH = Math.max(4, Math.round(sh * .0055f));
            for (int mi = 0; mi < spec.metrics.size(); mi++) {
                Map<String, Object> m = spec.metrics.get(mi);
                LinearLayout rowBox = new LinearLayout(context);
                rowBox.setOrientation(LinearLayout.VERTICAL);
                if (mi > 0) {
                    LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
                    rlp.topMargin = rowGap;
                    rowBox.setLayoutParams(rlp);
                }
                LinearLayout topRow = new LinearLayout(context);
                topRow.setOrientation(LinearLayout.HORIZONTAL);
                topRow.setGravity(Gravity.CENTER_VERTICAL);
                TextView mLabel = label((String) m.get("label"), body * .92f, false);
                mLabel.setAlpha(.82f);
                mLabel.setSingleLine(true);
                mLabel.setEllipsize(TextUtils.TruncateAt.END);
                topRow.addView(mLabel, new LinearLayout.LayoutParams(0, -2, 1f));
                if (m.containsKey("value")) {
                    TextView mVal = label((String) m.get("value"), body * .96f, true);
                    mVal.setFontFeatureSettings("tnum");
                    mVal.setSingleLine(true);
                    if (m.containsKey("color")) mVal.setTextColor(Color.parseColor((String) m.get("color")));
                    LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(-2, -2);
                    vlp.setMarginStart(pad / 2);
                    topRow.addView(mVal, vlp);
                }
                rowBox.addView(topRow, new LinearLayout.LayoutParams(-1, -2));
                if (m.containsKey("progress")) {
                    int pct = (int) m.get("progress");
                    int fillColor = m.containsKey("color") ? Color.parseColor((String) m.get("color")) : accent;
                    FrameLayout track = new FrameLayout(context);
                    GradientDrawable trackBg = new GradientDrawable();
                    trackBg.setColor(SurfaceStyle.isLight(baseRgb) ? 0x260F172A : 0x2AFFFFFF);
                    trackBg.setCornerRadius(barH / 2f);
                    track.setBackground(trackBg);
                    View fill = new View(context);
                    GradientDrawable fillBg = new GradientDrawable();
                    fillBg.setColor(fillColor);
                    fillBg.setCornerRadius(barH / 2f);
                    fill.setBackground(fillBg);
                    LinearLayout barRow = new LinearLayout(context);
                    barRow.setOrientation(LinearLayout.HORIZONTAL);
                    if (pct > 0) barRow.addView(fill, new LinearLayout.LayoutParams(0, barH, pct));
                    if (pct < 100) barRow.addView(new View(context), new LinearLayout.LayoutParams(0, barH, 100 - pct));
                    track.addView(barRow, new LayoutParams(-1, barH));
                    LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(-1, barH);
                    tlp.topMargin = Math.max(3, Math.round(pad * .22f));
                    rowBox.addView(track, tlp);
                }
                metricsBox.addView(rowBox);
            }
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(-1, -2);
            mlp.topMargin = Math.max(6, Math.round(pad * .65f));
            copy.addView(metricsBox, mlp);
        }
        if (overlayHeader) {
            copy.setPadding(copyPad, copyPad / 2, copyPad, copyPad);
            copy.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[]{(bg & 0xffffff) | 0xcc000000, Color.TRANSPARENT}));
        }
        if (headerHidden) {
            copy.setVisibility(GONE);
            if (!displayTitle.isEmpty()) setContentDescription(displayTitle);
        }
        media = new FrameLayout(context);
        media.setClipChildren(true);
        if (steadyMonitor) media.setBackgroundColor(Color.BLACK);
        picture = new ImageView(context);
        picture.setScaleType(cropMedia || sideImage ? ImageView.ScaleType.CENTER_CROP : ImageView.ScaleType.FIT_CENTER);
        placeholder = spec.video != null ? IconViews.styled(context, icon, pad * 3, accent, s.get("icon_color"), images) : null;
        still = new FrameLayout(context);
        videoTexture = spec.video != null ? new TextureView(context) : null;
        if (videoTexture != null) {
            media.addView(videoTexture, new LayoutParams(-1,-1));
            still.setBackgroundColor(0xff181818);
        }
        wallGrid = spec.wall != null ? new WallGrid(context, spec.wall, body, sw, sh, (String) s.get("wall_labels"), cropMedia) : null;
        if (wallGrid != null) {
            media.addView(wallGrid, 0, new LayoutParams(-1,-1));
            still.setVisibility(GONE);
        }
        media.addView(still, new LayoutParams(-1,-1));
        if (placeholder != null) still.addView(placeholder, new LayoutParams(pad * 3, pad * 3, Gravity.CENTER));
        still.addView(picture, new LayoutParams(-1,-1));
        if (spec.image != null && spec.image.containsKey("icon")) {
            int artSize = screenHeight / 7;
            View art = IconViews.styled(context, (String)spec.image.get("icon"), artSize,
                    accent, s.get("icon_color"), images);
            still.addView(art, 0, new LayoutParams(artSize, artSize, Gravity.CENTER));
            if (placeholder != null) placeholder.setVisibility(GONE);
            imagePending = true;
            art.post(this::reportVisibleImage);
        }
        int badgeGravity = (overlayHeader ? Gravity.BOTTOM : Gravity.TOP) | Gravity.START;
        if (spec.previewTimestamp > 0) {
            String localTime = java.time.format.DateTimeFormatter.ofLocalizedTime(java.time.format.FormatStyle.MEDIUM)
                    .withLocale(Locale.getDefault()).withZone(java.time.ZoneId.systemDefault())
                    .format(java.time.Instant.ofEpochSecond(spec.previewTimestamp));
            snapshotTime = addCornerBadge(still, "Snapshot · " + localTime, body * .8f, pad, badgeGravity, overlayHeader);
        } else snapshotTime = null;
        seenTime = videoTexture != null ? addCornerBadge(still, "", body * .8f, pad, badgeGravity, overlayHeader) : null;
        if (floatingHint) {
            int count = e.monitor.streams.size();
            String hintText = count > 1
                    ? "‹  " + (e.streamIndex + 1) + " / " + count + (displayTitle.isEmpty() ? "" : " · " + displayTitle) + "  ›    ↓ Actions"
                    : displayTitle.isEmpty() ? "↓ Actions" : displayTitle + "    ↓ Actions";
            monitorHint = label(hintText, body * .8f, false);
            monitorHint.setSingleLine(true);
            monitorHint.setEllipsize(TextUtils.TruncateAt.END);
            monitorHint.setTextColor(Color.WHITE);
            GradientDrawable pill = new GradientDrawable();
            pill.setColor(0xcc151515);
            pill.setCornerRadius(pad / 2f);
            monitorHint.setBackground(pill);
            monitorHint.setPadding(pad * 2 / 3, pad / 4, pad * 2 / 3, pad / 4);
            monitorHint.setAlpha(0);
            monitorHint.setVisibility(INVISIBLE);
            LayoutParams hintLp = new LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
            hintLp.topMargin = pad / 2;
            hintLp.leftMargin = pad / 2;
            hintLp.rightMargin = pad / 2;
            media.addView(monitorHint, hintLp);
        }
        caption = label("", body, true);
        caption.setGravity(Gravity.CENTER);
        caption.setBackgroundColor(0xc0000000);
        caption.setVisibility(GONE);
        // Keep status in the text area so fullscreen copy cannot cover it.
        if (!cameraCard && !emptyWebHeader && !emptyPhotoCopy) copy.addView(caption);
        else media.addView(caption, new LayoutParams(-2, -2, Gravity.CENTER));
        // Above the picture in the corner the still's labels use; it never covers the middle of the feed.
        backupBadge = videoTexture != null ? addCornerBadge(media, "", body * .8f, pad, badgeGravity, overlayHeader) : null;
        boolean controls = cameraCard && !spec.buttons.isEmpty();
        String visibility = (String) s.get("camera_buttons");
        iconCorner = (String) s.get("camera_icon_buttons");
        focusRing = (String) s.get("focus_ring");
        compactIcons = controls && ButtonGrid.compactIcons(visibility, iconCorner, spec.buttons);
        persistentIcons = compactIcons && "floating".equals(visibility);
        exposedIcons = compactIcons && (int)s.get("camera_icon_opacity") < 70;
        overlayButtons = persistentIcons || (controls && "on_focus".equals(visibility));
        cameraControls = controls ? new CameraControls(context, pad, compactIcons ? Color.TRANSPARENT : bg | 0xff000000,
                Math.round(sw * .32f), spec.buttons) : null;
        buttons = new LinearLayout(context);
        if (!spec.buttons.isEmpty()) {
            String spacing = (String) s.get("button_spacing");
            int gap = Math.max(2, Math.round(pad * ("compact".equals(spacing) ? .35f :
                    "roomy".equals(spacing) ? .8f : .55f)));
            String finish = (String) s.get("button_style");
            int line = Math.max(2, Math.round(sh * .0025f));
            int focusLine = SurfaceStyle.focusStrokePx(focusRing, sh, line);
            boolean strongFocus = !"normal".equals(focusRing);
            int extraPad = strongFocus && !compactIcons ? Math.max(2, focusLine - line) : 0;
            if (strongFocus && !compactIcons) {
                buttons.setClipChildren(false);
                buttons.setClipToPadding(false);
                copy.setClipChildren(false);
                copy.setClipToPadding(false);
            }
            String buttonShape = (String) s.get("button_shape");
            float radius = "pill".equals(buttonShape) ? sh : "square".equals(buttonShape) ? 0 : pad / 2f;
            boolean grid = spec.buttons.size() > 3;
            Typography buttonType = new Typography(s, "button", true);
            Typography iconType = new Typography(s, true);
            LinearLayout buttonRow = buttons;
            if (grid) {
                buttons.setOrientation(LinearLayout.VERTICAL);
                buttons.setGravity(Gravity.CENTER_HORIZONTAL);
            }
            for (Map<String, Object> button : spec.buttons) {
                if (grid && buttonCells.size() % ButtonGrid.columns(spec.buttons.size()) == 0) {
                    buttonRow = new LinearLayout(context);
                    buttonRow.setClipChildren(false);
                    buttonRow.setClipToPadding(false);
                    LinearLayout.LayoutParams row = new LinearLayout.LayoutParams(compactIcons ? -2 : -1, -2);
                    if (!buttonCells.isEmpty()) row.topMargin = gap;
                    buttons.addView(buttonRow, row);
                }
                // Keep the same measured lines during feedback. A long or multi-line
                // label must not peek out from behind the temporary button feedback.
                boolean styledLabel = buttonType.custom && button.containsKey("label");
                TextView label = label(new TextView(context) {
                    @Override protected void onDraw(Canvas canvas) {
                        if (getForeground() instanceof PressMark) return;
                        if (exposedIcons && !isSelected()) traceIcon(canvas, this);
                        super.onDraw(canvas);
                    }
                }, "", body, styledLabel ? buttonType : iconType);
                label.setText(buttonText(button, (String) button.get("label")));
                label.setContentDescription(buttonDescription(button));
                label.setGravity(Gravity.CENTER);
                Map<String, Object> colors = button.containsKey("style")
                        ? Settings.object(button.get("style"), "buttons") : java.util.Collections.emptyMap();
                int normalFill = buttonColor(s, colors, "background");
                int focusFill = buttonColor(s, colors, "focus_background");
                int normalText = buttonColor(s, colors, "text_color");
                int focusText = buttonColor(s, colors, "focus_text_color");
                int edge = LookFields.line(LookFields.buttonBorder(s, spec.requestedStyle, colors), sh);
                int borderColor = LookFields.borderColor(s, colors);
                Integer ringColor = LookFields.focusColor(s, colors);
                if (!compactIcons) {
                    StateListDrawable states = new StateListDrawable();
                    states.addState(BUTTON_STATES[0], buttonSurface(finish, focusFill, focusText, radius, line, focusLine, focusRing, true, edge, ringColor));
                    states.addState(BUTTON_STATES[1], buttonSurface(finish, normalFill, normalText, radius, line, focusLine, focusRing, false, edge, borderColor));
                    label.setBackground(states);
                }
                label.setTextColor(new ColorStateList(BUTTON_STATES, new int[]{
                        focusText, normalText}));
                LinearLayout.LayoutParams cell;
                if (compactIcons) {
                    int side = Math.round(Math.max(sh * .052f, body * 2.2f));
                    label.setPadding(0, 0, 0, 0);
                    label.setIncludeFontPadding(false);
                    // The Look's shape and finish; unselected faces let the picture through (camera_icon_opacity).
                    float iconRadius = "pill".equals(buttonShape) ? side / 2f : "square".equals(buttonShape) ? 0 : side * .28f;
                    int rest = (normalFill & 0xffffff)
                            | Math.round(Color.alpha(normalFill) * (int) s.get("camera_icon_opacity") / 100f) << 24;
                    StateListDrawable faces = new StateListDrawable();
                    faces.addState(BUTTON_STATES[0], buttonSurface(finish, focusFill, focusText, iconRadius, line, focusLine, focusRing, true, edge, ringColor));
                    faces.addState(BUTTON_STATES[1], buttonSurface(finish, rest, normalText, iconRadius, line, focusLine, focusRing, false, edge,
                            Style.scaleAlpha(borderColor, Math.round((int) s.get("camera_icon_opacity") * 2.55f))));
                    label.setBackground(faces);
                    if (exposedIcons) iconContrast(label, false);
                    cell = new LinearLayout.LayoutParams(side, side);
                } else if (cameraControls != null) {
                    label.setPadding(pad + extraPad, gap + extraPad, pad + extraPad, gap + extraPad);
                    label.setMinHeight(Math.round(sh * .043f));
                    label.setMaxLines(2);
                    label.setEllipsize(TextUtils.TruncateAt.END);
                    cell = new LinearLayout.LayoutParams(-2, -1);
                } else if (!button.containsKey("label")) {
                    label.setPadding(pad + extraPad, gap + extraPad, pad + extraPad, gap + extraPad); // icon-only: its own width
                    cell = new LinearLayout.LayoutParams(-2, -1);
                } else {
                    label.setPadding(gap + extraPad, gap + extraPad, gap + extraPad, gap + extraPad);
                    cell = new LinearLayout.LayoutParams(0, -1, 1f);
                }
                if (grid && !compactIcons) {
                    label.setPadding(gap + extraPad, gap, gap + extraPad, gap);
                    cell = new LinearLayout.LayoutParams(0, -1, 1f);
                }
                if (styledLabel || grid && !compactIcons) {
                    // Keep two rows inside a small PiP, even with wide fonts and long labels.
                    label.setMaxLines(2);
                    label.setEllipsize(TextUtils.TruncateAt.END);
                    int px = Math.max(2, Math.round(label.getTextSize()));
                    label.setAutoSizeTextTypeUniformWithConfiguration(Math.max(1, px * 3 / 4), px, 1, TypedValue.COMPLEX_UNIT_PX);
                }
                if (buttonRow.getChildCount() > 0) cell.setMarginStart(gap);
                buttonRow.addView(label, cell);
                buttonCells.add(label);
            }
            backHint = makeBackHint(body, pad);
            backHint.setVisibility(GONE);
            pauseHint = label("Pause playback to use buttons", body * .8f, false);
            pauseHint.setVisibility(GONE);
            if (cameraControls != null) {
                cameraControls.addButtons(buttons);
                // The circles carry no hint lines; Back still closes the card.
                if (!compactIcons) {
                    cameraControls.addView(backHint, new LinearLayout.LayoutParams(-2, -2));
                    cameraControls.addView(pauseHint, new LinearLayout.LayoutParams(-2, -2));
                }
            } else {
                boolean hasCopyText = !emptyPhotoHeaderView && !buttonsOnly || (!single && !ticker && !spec.message.isEmpty())
                        || hasFrom || (!single && !spec.metrics.isEmpty());
                LinearLayout.LayoutParams row = new LinearLayout.LayoutParams(-1, -2);
                row.topMargin = hasCopyText ? 2 * gap : 0;
                copy.addView(buttons, row);
                LinearLayout.LayoutParams hintParams = new LinearLayout.LayoutParams(-1, -2);
                hintParams.topMargin = gap;
                LinearLayout.LayoutParams pauseParams = new LinearLayout.LayoutParams(hintParams);
                if (hasSurface && !"none".equals(illustration) || buttonsOnly && opacityPct == 0) {
                    // Keep the small remote hint legible over moving highlights, and below a page that floats over the TV.
                    GradientDrawable backing = new GradientDrawable();
                    backing.setColor(0xdc000000 | baseRgb);
                    backing.setCornerRadius(pad * .4f);
                    backHint.setBackground(backing);
                    backHint.setPadding(pad / 3, gap / 3, pad / 3, gap / 3);
                    hintParams.width = LayoutParams.WRAP_CONTENT;
                    hintParams.gravity = Gravity.END;
                }
                copy.addView(backHint, hintParams);
                copy.addView(pauseHint, pauseParams);
            }
        } else {
            backHint = null;
            pauseHint = null;
        }
        media.setVisibility(spec.video != null || spec.wall != null || spec.web != null || imagePending ? VISIBLE : GONE);
        if (spec.web != null) {
            webNote = label("", body, true);
            setWebPage(new WebPage(context, spec.web, sw, sh));
        }
        if (sideImage) {
            sideRow.setOrientation(LinearLayout.HORIZONTAL);
            sideRow.setGravity(Gravity.CENTER_VERTICAL);
            final float thumbRadius = Math.max(4f, basePad * .5f);
            media.setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override public void getOutline(View view, android.graphics.Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), full ? 0f : thumbRadius);
                }
            });
            media.setClipToOutline(true);
            LinearLayout.LayoutParams thumbLp = new LinearLayout.LayoutParams(sideThumb, sideThumb);
            thumbLp.topMargin = copyPad;
            thumbLp.bottomMargin = copyPad;
            if (sideImageRight) thumbLp.setMarginEnd(copyPad);
            else thumbLp.setMarginStart(copyPad);
            LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(0, -2, 1f);
            if (sideImageRight) {
                sideRow.addView(copy, copyLp);
                sideRow.addView(media, thumbLp);
            } else {
                sideRow.addView(media, thumbLp);
                sideRow.addView(copy, copyLp);
            }
            column.addView(sideRow, new LinearLayout.LayoutParams(-1, -2));
        } else {
            if (!headerHidden && !overlayHeader && !buttonsOnly) column.addView(copy);
            column.addView(media, new LinearLayout.LayoutParams(-1, compactMediaHeight));
            if (buttonsOnly) column.addView(copy);
        }
        if (cameraControls != null && !overlayButtons) column.addView(cameraControls, new LinearLayout.LayoutParams(-1,-2));
        addView(column, new LayoutParams(-1,-2));
        if (overlayHeader) addView(copy, new LayoutParams(-1, -2, Gravity.TOP));
        if (overlayButtons) {
            controlsVisible = persistentIcons;
            cameraControls.getBackground().setAlpha(232);
            cameraControls.setAlpha(controlsVisible ? 1f : 0f);
            cameraControls.setTranslationY(controlsVisible ? 0f : controlsSlide());
            cameraControls.setImportantForAccessibility(controlsVisible
                    ? IMPORTANT_FOR_ACCESSIBILITY_AUTO : IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            addView(cameraControls, new LayoutParams(-1, -2));
        }
        boolean showProgress = "bottom".equals(s.get("progress_bar")) && !spec.sticky();
        progressTotalMs = showProgress ? 1000L * (int) s.get("duration") : 0;
        progressDeadline = e.deadline;
        showLive();
        if (showProgress) {
            int trackH = Math.max(3, Math.round(.004f * sh));
            FrameLayout track = new FrameLayout(context);
            track.setBackgroundColor(0x33FFFFFF);
            progressBar = new View(context);
            int barColor = border > 0 && accent == color(s, "border_color") ? color(s, "title_color") : accent;
            progressBar.setBackgroundColor(barColor);
            progressBar.setPivotX(0);
            track.addView(progressBar, new LayoutParams(-1, -1));
            LayoutParams trackLp = new LayoutParams(-1, trackH, Gravity.BOTTOM | Gravity.START);
            if (border > 0) {
                trackLp.bottomMargin = border;
                trackLp.leftMargin = border;
                trackLp.rightMargin = border;
            }
            addView(track, trackLp);
        } else progressBar = null;
        bar = new View(context);
        bar.setBackgroundColor(accent);
        // Height 0 here: onMeasure gives the bar the card's height. A MATCH_PARENT bar would take the
        // whole AT_MOST screen height and stretch every non-fullscreen card to a full-height column.
        if ("underline".equals(accentStyle)) addView(bar, new LayoutParams(-1, 2, Gravity.BOTTOM));
        else if ("bar".equals(accentStyle)) addView(bar, new LayoutParams(Math.max(1, Math.round(.004f * sh)), 0,
                placement.endsWith("left") ? Gravity.RIGHT : Gravity.LEFT));
        setExpanded(!pill && e.expanded, sw);
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        super.onMeasure(widthSpec, heightSpec);
        if (bar.getParent() != null && bar.getLayoutParams().height == 0) bar.measure(MeasureSpec.makeMeasureSpec(bar.getLayoutParams().width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(getMeasuredHeight(), MeasureSpec.EXACTLY));
    }

    private View makeLiveBadge(String mode, Object colorPref, float size, int pad) {
        if ("hide".equals(mode)) return null;
        boolean auto = "auto".equals(colorPref);
        int custom = auto ? 0 : Color.parseColor((String) colorPref);
        if ("show".equals(mode)) {
            TextView text = label(getContext().getString(R.string.live), size, true);
            if (!auto) text.setTextColor(custom);
            return text;
        }
        LinearLayout box = new LinearLayout(getContext());
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        int dotSize = Math.max(6, Math.round(size * .55f));
        View dotView = new View(getContext());
        dotView.setBackground(circle(!auto ? custom : 0xFFFF5252));
        box.addView(dotView, new LinearLayout.LayoutParams(dotSize, dotSize));
        if ("dot_live".equals(mode)) {
            TextView text = label(getContext().getString(R.string.live), size, true);
            if (!auto) text.setTextColor(custom);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.setMarginStart(Math.max(4, pad / 4));
            box.addView(text, lp);
        }
        return box;
    }

    private View makeBackHint(float body, int pad) {
        LinearLayout hint = new LinearLayout(getContext());
        hint.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        hint.setContentDescription(getContext().getString(R.string.back_hint));
        hint.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        TextView key = label(getContext().getString(R.string.back), body * .72f, true);
        key.setIncludeFontPadding(false);
        GradientDrawable outline = new GradientDrawable();
        outline.setColor(Color.TRANSPARENT);
        outline.setStroke(Math.max(1, Math.round(screenHeight * .001f)),
                Style.scaleAlpha((textColor & 0x00ffffff) | 0x99000000, textColor >>> 24));
        outline.setCornerRadius(pad * .24f);
        key.setBackground(outline);
        key.setPaddingRelative(pad / 3, 1, pad / 3, 1);
        key.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        hint.addView(key);
        TextView action = label(getContext().getString(R.string.to_close), body * .72f, false);
        action.setIncludeFontPadding(false);
        action.setAlpha(.8f);
        action.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -2);
        params.setMarginStart(Math.max(2, pad / 3));
        hint.addView(action, params);
        return hint;
    }

    private static int color(Map<String, Object> fields, String key) {
        return Color.parseColor((String) fields.get(key));
    }

    private static int buttonColor(Map<String, Object> style, Map<String, Object> overrides, String key) {
        return Color.parseColor((String) overrides.getOrDefault(key, style.get("button_" + key)));
    }

    private static GradientDrawable buttonFace(int fill, float radius) {
        GradientDrawable surface = new GradientDrawable();
        surface.setColor(fill);
        surface.setCornerRadius(radius);
        return surface;
    }

    /** edge is the border at rest, or the ring of a selected button; null keeps the usual ring. */
    private static Drawable buttonSurface(String finish, int fill, int text, float radius,
            int line, int focusLine, String focusRing, boolean selected, int border, Integer edge) {
        if (Style.proButton(finish))
            return new ButtonFace(finish, fill, text, radius, line, focusLine, focusRing, selected, border, edge);
        GradientDrawable face = buttonFace(fill, radius);
        Drawable base = face;
        int contrast = Color.luminance(fill) > .179f ? Color.BLACK : Color.WHITE;
        boolean strong = "strong".equals(focusRing) || "large".equals(focusRing);
        if (selected && (strong || edge != null)) {
            if (edge != null) {
                contrast = edge;
                focusLine = Math.max(strong ? focusLine : line, border);
            }
            face.setStroke(focusLine, contrast);
            GradientDrawable inner = new GradientDrawable();
            inner.setColor(Color.TRANSPARENT);
            int rim = Math.max(2, focusLine / 3);
            inner.setStroke(rim, SurfaceStyle.focusBackingColor(contrast));
            inner.setCornerRadius(Math.max(0f, radius - focusLine));
            LayerDrawable composed = new LayerDrawable(new Drawable[]{face, inner});
            composed.setLayerInset(1, focusLine, focusLine, focusLine, focusLine);
            base = composed;
        } else if (selected) {
            face.setStroke(line, (contrast & 0xffffff) | 0xd9000000);
        } else if (border > 0) {
            face.setStroke(border, edge);
        } else if ("outline".equals(finish)) {
            face.setStroke(line, Style.scaleAlpha((text & 0xffffff) | 0x99000000, text >>> 24));
        }
        if ("raised".equals(finish)) {
            LayerDrawable raised = new LayerDrawable(new Drawable[]{buttonFace(Color.argb(Color.alpha(fill),
                    Color.red(fill) / 2, Color.green(fill) / 2, Color.blue(fill) / 2), radius), base});
            raised.setLayerInset(1, 0, 0, 0, 2 * line);
            return raised;
        }
        if ("underline".equals(finish)) {
            GradientDrawable rule = buttonFace(Style.scaleAlpha((text & 0xffffff) | (selected ? 0xe6000000 : 0x99000000),
                    text >>> 24), line);
            LayerDrawable underlined = new LayerDrawable(new Drawable[]{base, rule});
            underlined.setLayerGravity(1, Gravity.BOTTOM | Gravity.FILL_HORIZONTAL);
            underlined.setLayerHeight(1, line);
            underlined.setLayerInset(1, 4 * line, 0, 4 * line, line);
            return underlined;
        }
        return base;
    }

    private static GradientDrawable circle(int color) {
        GradientDrawable background = new GradientDrawable();
        background.setShape(GradientDrawable.OVAL);
        background.setColor(color);
        return background;
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        int w = getWidth(), h = getHeight();
        if (frostSheenPaint != null && !full && w > 0 && h > 0) {
            if (w != lastFrostW || h != lastFrostH) {
                lastFrostW = w;
                lastFrostH = h;
                frostSheenPaint.setShader(new android.graphics.LinearGradient(
                        0, 0, 0, h * .55f, frostSheenColors[0], frostSheenColors[1], android.graphics.Shader.TileMode.CLAMP));
            }
            canvas.drawRoundRect(0, 0, w, h, frameRadius, frameRadius, frostSheenPaint);
        }
        super.dispatchDraw(canvas);
        if (frostRimPaint != null && !full && w > 2 && h > 2) {
            float half = frostRimPaint.getStrokeWidth() * .5f;
            canvas.drawRoundRect(half, half, w - half, h - half,
                    Math.max(0f, frameRadius - half), Math.max(0f, frameRadius - half), frostRimPaint);
        }
        if (bracketPaint != null && !full && w > 24 && h > 24) {
            float inset = Math.max(bracketStroke, Math.min(10f, frameRadius * .35f));
            float arm = Math.max(14f, Math.min(30f, Math.min(w, h) * .16f));
            float l = inset, t = inset, r = w - inset, b = h - inset;
            // Top-left, top-right, bottom-left, bottom-right L-brackets (zero allocations).
            canvas.drawLine(l, t, l + arm, t, bracketPaint);
            canvas.drawLine(l, t, l, t + arm, bracketPaint);
            canvas.drawLine(r - arm, t, r, t, bracketPaint);
            canvas.drawLine(r, t, r, t + arm, bracketPaint);
            canvas.drawLine(l, b, l + arm, b, bracketPaint);
            canvas.drawLine(l, b - arm, l, b, bracketPaint);
            canvas.drawLine(r - arm, b, r, b, bracketPaint);
            canvas.drawLine(r, b - arm, r, b, bracketPaint);
        }
        if (hudFocusWidth > 0 && !full && w > 0 && h > 0) drawHudFocus(canvas, w, h);
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed,l,t,r,b);
        int w = r-l, h = b-t;
        if ("radial".equals(surfaceMode) && w > 0 && h > 0) {
            shape.setGradientRadius(Math.max(1f, Math.max(w, h) * .95f));
        }
        float fraction = presentedFull < 0 ? (full ? 1 : 0) : presentedFull;
        setFrameRadius(Math.round(cornerRadius(h)) * (1-fraction));
        if (cameraCard) {
            layoutCamera(w, h, fraction);
        } else if (presentedFull >= 0 && (fraction > 0 || full)) {
            int copyHeight = copy.getMeasuredHeight();
            int top = Math.round((h-copyHeight)*fraction);
            column.layout(0,0,w,h);
            copy.layout(0,top,w,top+copyHeight);
            copy.setTranslationZ(1);
            int mediaTop = Math.round(copyHeight*(1-fraction));
            int mediaHeight = Math.max(1,h-mediaTop);
            media.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(mediaHeight, MeasureSpec.EXACTLY));
            media.layout(0,mediaTop,w,h);
        } else copy.setTranslationZ(0);
        fitVideo(1, 1);
        frameImage(picture, framing, fraction);
        if (morphing) morphCamera(morphFraction, morphSx, morphSy);
    }

    private float cornerRadius(float h) {
        return "pill".equals(corner) ? h/2f : screenHeight * ("small".equals(corner) ? .012f
                : "medium".equals(corner) ? .02f : "large".equals(corner) ? .03f : 0f);
    }

    /** Fits the video players in the media at the video's shape as seen through screen scales kx, ky. */
    private void fitVideo(float kx, float ky) {
        if (media.getWidth() <= 0 || media.getHeight() <= 0) return;
        if (videoTexture != null && videoAspect > 0)
            fit(videoTexture, 0, 0, videoTexture.getLayoutParams().width, videoTexture.getLayoutParams().height,
                    videoAspect, kx, ky);
        if (imageVideo != null && imageVideo.getParent() == media && videoAspect > 0
                && imageVideo.getLayoutParams().width > 0 && imageVideo.getLayoutParams().height > 0)
            fit(imageVideo, 0, 0, imageVideo.getLayoutParams().width, imageVideo.getLayoutParams().height,
                    videoAspect, kx, ky);
        if (webVideo != null && webVideo.getParent() == media) {
            // The page shows the video at its own shape inside the screen-sized box; fit that picture.
            float aspect = videoAspect > 0 ? videoAspect : media.getWidth() * kx / (media.getHeight() * ky);
            float w = Math.min(screenWidth, screenHeight * aspect), h = w / aspect;
            fit(webVideo, (screenWidth - w) / 2, (screenHeight - h) / 2, w, h, aspect, kx, ky);
        }
    }

    /**
     * Places view v, whose content occupies (x, y, w, h) of its own layout, so that content shows at the given shape,
     * as large as fits and centered in the media, when media pixels reach the screen scaled by kx, ky.
     */
    private void fit(View v, float x, float y, float w, float h, float aspect, float kx, float ky) {
        float mediaW = media.getWidth() * kx, mediaH = media.getHeight() * ky;
        if (framing != null && (v == videoTexture || v == imageVideo || v == webVideo)) {
            float expanded = morphing ? morphFraction : presentedFull >= 0 ? presentedFull : full ? 1 : 0;
            float[] rect = framing.rect(mediaW, mediaH, aspect, expanded);
            float sx = rect[2] / (kx * Math.max(1f, w)), sy = rect[3] / (ky * Math.max(1f, h));
            place(v, sx, sy, rect[0] / kx - x * sx - v.getLeft(), rect[1] / ky - y * sy - v.getTop());
            return;
        }
        float shownW = cropMedia ? Math.max(mediaW, mediaH * aspect) : Math.min(mediaW, mediaH * aspect);
        float shownH = shownW / aspect;
        float localW = shownW / kx, localH = shownH / ky;
        float sx = localW / Math.max(1f, w), sy = localH / Math.max(1f, h);
        place(v, sx, sy, (media.getWidth() - localW) / 2 - x * sx - v.getLeft(),
                (media.getHeight() - localH) / 2 - y * sy - v.getTop());
    }

    /** Only transform the photo. Its capture timestamp and accessibility labels stay in the viewport. */
    static void frameImage(ImageView image, CameraCrop crop, float expanded) {
        if (crop == null || image.getWidth() < 1 || image.getHeight() < 1 || image.getDrawable() == null) return;
        float w = image.getDrawable().getIntrinsicWidth(), h = image.getDrawable().getIntrinsicHeight();
        if (w <= 0 || h <= 0) return;
        float[] rect = crop.rect(image.getWidth(), image.getHeight(), w/h, expanded);
        android.graphics.Matrix matrix = new android.graphics.Matrix();
        matrix.setScale(rect[2]/w, rect[3]/h);
        matrix.postTranslate(rect[0], rect[1]);
        image.setScaleType(ImageView.ScaleType.MATRIX);
        image.setImageMatrix(matrix);
    }

    private static void place(View v, float sx, float sy, float tx, float ty) {
        v.setPivotX(0);
        v.setPivotY(0);
        v.setScaleX(sx);
        v.setScaleY(sy);
        v.setTranslationX(tx);
        v.setTranslationY(ty);
    }

    /**
     * Draws a camera card at a fullscreen fraction (0 compact, 1 fullscreen) while it stays laid out compact and its
     * window scales it by sx, sy (PLAN-20261201-monitor-buttons T14). Header, media, picture and buttons take the
     * places the layout would give them at that fraction by transforms alone: the picture keeps its shape, the header
     * slides and fades, the buttons keep their size, and nothing is laid out per frame.
     */
    void morphCamera(float fraction, float sx, float sy) {
        morphing = true;
        morphFraction = fraction;
        morphSx = sx;
        morphSy = sy;
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0 || media.getHeight() <= 0) return;
        float rest = 1 - fraction;
        int header = headerHidden || overlayHeader ? 0 : copy.getMeasuredHeight();
        int copyHeight = headerHidden ? 0 : copy.getMeasuredHeight();
        int controlsHeight = cameraControls == null ? 0 : cameraControls.getMeasuredHeight();
        int reservedControls = overlayButtons ? 0 : controlsHeight;
        if (!headerHidden) {
            copy.setTranslationY(-copyHeight * fraction);
            // The header is drawn at the window's scale, so it fades in late rather than show stretched.
            copy.setAlpha(briefHeader && briefDismissed ? 0f : rest * rest);
        }
        bar.setAlpha(rest);
        float top = header * rest, bottom = Math.max(top + 1, h - reservedControls * rest / sy);
        float mediaScale = (bottom - top) / media.getHeight();
        place(media, 1, mediaScale, 0, top - media.getTop());
        float kx = sx, ky = sy * mediaScale;
        fitVideo(kx, ky);
        frameImage(picture, framing, fraction);
        fit(still, 0, 0, media.getWidth(), media.getHeight(), media.getWidth() / (float) media.getHeight(), kx, ky);
        // Badges and cell labels keep their real size while the picture under them scales.
        badgeScale(1 / (still.getScaleX() * kx));
        if (floatingHint && monitorHint != null) WallGrid.hang(monitorHint, 1 / kx, .5f, 0);
        if (wallGrid != null) {
            fit(wallGrid, 0, 0, media.getWidth(), media.getHeight(), media.getWidth() / (float) media.getHeight(), kx, ky);
            wallGrid.labelScale(1 / (wallGrid.getScaleX() * kx));
        }
        // A status over the picture ("Reconnecting…") keeps its size at the media's center.
        caption.setPivotX(caption.getWidth() / 2f);
        caption.setPivotY(caption.getHeight() / 2f);
        caption.setScaleX(1 / kx);
        caption.setScaleY(1 / ky);
        backupScale(1 / kx, 1 / ky);
        if (!steadyMonitor) media.setBackgroundColor(Math.round(255 * fraction) << 24);
        if (cameraControls != null) {
            cameraControls.animate().cancel();
            float width = w * sx, height = h * sy;
            int controlsWidth = cameraControls.getMeasuredWidth();
            boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
            float inset = overlayButtons
                    ? CardMotion.mix(compactIcons ? basePad : basePad / 2f, screenHeight * .035f, fraction)
                    : screenHeight * .035f * fraction;
            boolean leftSide = rtl != "bottom_start".equals(iconCorner);
            float left = compactIcons ? (leftSide ? inset : width - controlsWidth - inset)
                    : overlayButtons ? (width - controlsWidth) / 2f
                    : CardMotion.mix(rtl ? width - controlsWidth : 0, (width - controlsWidth) / 2f, fraction);
            float baseline = compactIcons && "top_end".equals(iconCorner)
                    ? inset + iconHeaderOffset(fraction) * sy + controlsHeight : height - inset;
            place(cameraControls, 1 / sx, 1 / sy, left / sx - cameraControls.getLeft(),
                    (baseline - controlsHeight) / sy - cameraControls.getTop());
            cameraControls.getBackground().setAlpha(overlayButtons ? 232 : Math.round(232 * fraction));
            if (overlayButtons) cameraControls.setAlpha(controlsVisible ? 1f : 0f);
        }
        setFrameRadius(Math.round(cornerRadius(h * sy)) * rest / (float) Math.sqrt(sx * sy));
        decoration.setAlpha(rest);
    }

    /** The Backup view badge sits in media, so it undoes media's own stretch from the corner it hangs in. */
    private void backupScale(float x, float y) {
        if (backupBadge == null) return;
        backupBadge.setPivotX(getLayoutDirection() == LAYOUT_DIRECTION_RTL ? backupBadge.getWidth() : 0);
        backupBadge.setPivotY(overlayHeader ? backupBadge.getHeight() : 0);
        backupBadge.setScaleX(x);
        backupBadge.setScaleY(y);
    }

    private void badgeScale(float s) {
        float side = getLayoutDirection() == LAYOUT_DIRECTION_RTL ? 1 : 0;
        float vertical = overlayHeader ? 1 : 0;
        if (seenTime != null) WallGrid.hang(seenTime, s, side, vertical);
        if (snapshotTime != null) WallGrid.hang(snapshotTime, s, side, vertical);
    }

    /** Ends morphCamera: the children return to their layout, which runs again. */
    void endCameraMorph() {
        if (!morphing) return;
        morphing = false;
        if (!headerHidden) copy.setTranslationY(0);
        place(media, 1, 1, 0, 0);
        place(still, 1, 1, 0, 0);
        badgeScale(1);
        if (floatingHint && monitorHint != null) WallGrid.hang(monitorHint, 1, .5f, 0);
        if (wallGrid != null) {
            place(wallGrid, 1, 1, 0, 0);
            wallGrid.labelScale(1);
        }
        if (cameraControls != null) {
            cameraControls.animate().cancel();
            place(cameraControls, 1, 1, 0, overlayButtons && !controlsVisible ? controlsSlide() : 0);
            if (overlayButtons) cameraControls.setAlpha(controlsVisible ? 1f : 0f);
        }
        caption.setScaleX(1);
        caption.setScaleY(1);
        backupScale(1, 1);
        media.setBackgroundColor(full || steadyMonitor ? Color.BLACK : Color.TRANSPARENT);
        decoration.setAlpha(1);
        requestLayout();
    }

    /** Keep a single media hierarchy through a resize, including when the remote reverses it. */
    private void layoutCamera(int w, int h, float fraction) {
        column.layout(0, 0, w, h);
        int header = headerHidden || overlayHeader ? 0 : copy.getMeasuredHeight();
        int copyHeight = headerHidden ? 0 : copy.getMeasuredHeight();
        int controlsHeight = cameraControls == null ? 0 : cameraControls.getMeasuredHeight();
        int reservedControls = overlayButtons ? 0 : controlsHeight;
        int top = Math.round(header * (1 - fraction));
        int bottom = Math.max(top + 1, h - Math.round(reservedControls * (1 - fraction)));
        if (!headerHidden) {
            int copyBottom = Math.round(copyHeight * (1 - fraction));
            copy.layout(0, copyBottom - copyHeight, w, copyBottom);
            copy.setAlpha(briefHeader && briefDismissed ? 0f : 1 - fraction);
            copy.setImportantForAccessibility(fraction == 1 || (briefHeader && briefDismissed)
                    ? IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS : IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        }
        if (media.getMeasuredWidth() != w || media.getMeasuredHeight() != bottom - top)
            media.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(bottom - top, MeasureSpec.EXACTLY));
        media.layout(0, top, w, bottom);
        bar.setAlpha(1 - fraction);
        if (cameraControls == null) return;
        int controlsWidth = cameraControls.getMeasuredWidth();
        boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
        int inset = Math.round(overlayButtons
                ? CardMotion.mix(compactIcons ? basePad : basePad / 2f, screenHeight * .035f, fraction)
                : screenHeight * .035f * fraction);
        boolean leftSide = rtl != "bottom_start".equals(iconCorner);
        int left = compactIcons ? (leftSide ? inset : w - controlsWidth - inset)
                : overlayButtons ? Math.round((w - controlsWidth) / 2f)
                : Math.round(CardMotion.mix(rtl ? w - controlsWidth : 0,(w-controlsWidth)/2f,fraction));
        int baseline = compactIcons && "top_end".equals(iconCorner)
                ? inset + Math.round(iconHeaderOffset(fraction)) + controlsHeight : h - inset;
        cameraControls.layout(left, baseline-controlsHeight, left+controlsWidth, baseline);
        cameraControls.getBackground().setAlpha(overlayButtons ? 232 : Math.round(232 * fraction));
        cameraControls.reveal(buttonCells.get(selected));
    }

    /** Top-corner icon buttons sit below the header, whether it is a bar above the video or drawn over it;
     *  the header leaves as the card expands. */
    private float iconHeaderOffset(float fraction) {
        return !headerHidden ? copy.getMeasuredHeight() * (1 - fraction) : 0;
    }

    private final class CameraControls extends LinearLayout {
        private final int maxExpandedWidth;
        private final java.util.List<Map<String,Object>> specs;
        private final android.widget.HorizontalScrollView actions;
        private LinearLayout row;

        CameraControls(Context context, int pad, int background, int maxExpandedWidth,
                java.util.List<Map<String,Object>> specs) {
            super(context);
            this.specs = specs;
            this.maxExpandedWidth = maxExpandedWidth;
            setOrientation(VERTICAL);
            int edge = compactIcons ? 0 : pad/2;
            setPadding(edge, edge, edge, edge);
            setGravity(Gravity.CENTER);
            GradientDrawable surface = new GradientDrawable();
            surface.setColor(background);
            surface.setCornerRadius(pad);
            surface.setAlpha(0);
            setBackground(surface);
            actions = new android.widget.HorizontalScrollView(context);
            actions.setHorizontalScrollBarEnabled(false);
            actions.setFocusable(false);
            actions.setDescendantFocusability(FOCUS_BLOCK_DESCENDANTS);
        }

        void addButtons(LinearLayout buttons) {
            row = buttons;
            if (specs.size() > 3) {
                // Rows of equal-width cells fit the viewport. Keep horizontal scrolling
                // for the legacy one-row layout and its variable-width labels.
                addView(buttons, new LinearLayout.LayoutParams(compactIcons ? -2 : -1, -2));
                return;
            }
            actions.addView(buttons, new FrameLayout.LayoutParams(-2, -2));
            addView(actions, new LinearLayout.LayoutParams(-1, -2));
        }

        void reveal(View selected) {
            int viewport = actions.getWidth();
            if (viewport <= 0) return;
            int left = actions.getScrollX();
            if (selected.getLeft() < left) actions.scrollTo(selected.getLeft(), 0);
            else if (selected.getRight() > left + viewport) actions.scrollTo(selected.getRight() - viewport, 0);
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int measured = MeasureSpec.getSize(widthSpec);
            if (specs.size() > 3 && compactIcons) {
                super.onMeasure(MeasureSpec.makeMeasureSpec(measured, MeasureSpec.AT_MOST), heightSpec);
                return;
            }
            if (compactIcons) {
                int width = getPaddingLeft() + getPaddingRight();
                for (int i=0; i<row.getChildCount(); i++) {
                    LayoutParams cell = (LayoutParams) row.getChildAt(i).getLayoutParams();
                    width += cell.width + cell.getMarginStart();
                }
                if (MeasureSpec.getMode(widthSpec) != MeasureSpec.UNSPECIFIED) width = Math.min(width, measured);
                super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightSpec);
                return;
            }
            float fraction = presentedFull < 0 ? (full ? 1 : 0) : presentedFull;
            int compact = overlayButtons ? Math.max(1, measured - basePad) : measured;
            int width = Math.round(CardMotion.mix(compact, Math.min(measured,maxExpandedWidth), fraction));
            if (specs.size() > 3) {
                super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightSpec);
                return;
            }
            int available = width - getPaddingLeft() - getPaddingRight();
            for (int i=0; i<row.getChildCount(); i++)
                available -= ((LayoutParams)row.getChildAt(i).getLayoutParams()).getMarginStart();
            // Icon-only buttons keep a compact, square-ish width; labelled buttons share the rest.
            java.util.List<Integer> labelled = new java.util.ArrayList<>();
            for (int i=0; i<row.getChildCount(); i++) {
                if (specs.get(i).containsKey("label")) { labelled.add(i); continue; }
                TextView icon = (TextView)row.getChildAt(i);
                icon.measure(MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                        MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
                int side = Math.max(icon.getMeasuredWidth(), icon.getMinHeight());
                if (icon.getMinWidth() != side) icon.setMinWidth(side);
                if (icon.getMaxWidth() != side) icon.setMaxWidth(side);
                available -= side;
            }
            boolean pair = labelled.size() == 2 && hasDismiss
                    && labelled.stream().anyMatch(i -> "expand".equals(specs.get(i).get("action")));
            int remaining = Math.max(0, available);
            for (int k=0; k<labelled.size(); k++) {
                int i = labelled.get(k);
                int share = k == labelled.size()-1 ? remaining : pair
                        ? Math.round(available * ("expand".equals(specs.get(i).get("action")) ? .6f : .4f))
                        : available / labelled.size();
                TextView button = (TextView)row.getChildAt(i);
                int limit = Math.max(1, available);
                if (button.getMaxWidth() != limit) button.setMaxWidth(limit);
                if (button.getMinWidth() != Math.max(0,share)) button.setMinWidth(Math.max(0,share));
                remaining -= share;
            }
            super.onMeasure(MeasureSpec.makeMeasureSpec(width,MeasureSpec.EXACTLY),heightSpec);
        }
    }

    private void setFrameRadius(float radius) {
        if (frameRadius == radius) return;
        frameRadius = radius;
        decoration.invalidate();
        shape.setCornerRadius(radius);
        stroke.setCornerRadius(radius);
        invalidateOutline();
    }

    boolean coversStatus() { return (cameraCard || spec.image != null) && (full || presentedFull > 0); }

    void setExpanded(boolean expanded, int screenWidth) {
        if (full == expanded || "strip".equals(layout)) return;
        full = expanded;
        syncLight();
        if (wallGrid != null) wallGrid.expanded(full);
        if (webPage != null) webPage.expanded(full);
        if (cameraCard || spec.image != null) media.setBackgroundColor(full || steadyMonitor ? Color.BLACK : Color.TRANSPARENT);
        placement = full ? "fullscreen" : compactPlacement;
        width = full ? screenWidth : compactWidth;
        // Only move the caption and controls. The media view stays attached to its decoder.
        if (!cameraCard && full) {
            if (copy.getParent() != null) ((android.view.ViewGroup) copy.getParent()).removeView(copy);
            if (sideImage && media.getParent() == sideRow) {
                sideRow.removeView(media);
                column.removeView(sideRow);
                column.addView(media, new LinearLayout.LayoutParams(-1, -1));
                media.invalidateOutline();
            }
            if (CardFrame.shouldAttachCopyOnToggle(headerHidden, true, sideImage)) {
                copy.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0, 0xe6000000}));
                addView(copy, indexOfChild(bar), new LayoutParams(-1, -2, Gravity.BOTTOM));
            }
            if (spec.image != null) bar.setAlpha(0f);
            setFrameRadius(0);
        } else if (!cameraCard) {
            removeView(copy);
            copy.setBackground(null);
            if (spec.image != null) bar.setAlpha(1f);
            if (sideImage) {
                if (media.getParent() == column) column.removeView(media);
                sideRow.removeAllViews();
                LinearLayout.LayoutParams thumbLp = new LinearLayout.LayoutParams(sideThumb, sideThumb);
                thumbLp.topMargin = copy.getPaddingTop();
                thumbLp.bottomMargin = copy.getPaddingBottom();
                if (sideImageRight) thumbLp.setMarginEnd(copy.getPaddingEnd());
                else thumbLp.setMarginStart(copy.getPaddingStart());
                LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(0, -2, 1f);
                if (sideImageRight) {
                    sideRow.addView(copy, copyLp);
                    sideRow.addView(media, thumbLp);
                } else {
                    sideRow.addView(media, thumbLp);
                    sideRow.addView(copy, copyLp);
                }
                if (sideRow.getParent() == null) column.addView(sideRow, 0, new LinearLayout.LayoutParams(-1, -2));
                media.invalidateOutline();
            } else if (CardFrame.shouldAttachCopyOnToggle(headerHidden, false, false)) {
                column.addView(copy, buttonsOnly ? -1 : 0, new LinearLayout.LayoutParams(-1, -2));
            }
        }
        if (!cameraCard && (emptyPhotoHeaderView || buttonsOnly)) headerView.setVisibility(GONE);
        if (!cameraCard && caption.getText().length() == 0) caption.setVisibility(GONE);
        picture.setScaleType(!full && (cropMedia || sideImage)
                ? ImageView.ScaleType.CENTER_CROP : ImageView.ScaleType.FIT_CENTER);
        if (!cameraCard) {
            column.setLayoutParams(new LayoutParams(-1, full ? -1 : -2));
            if (!sideImage || full) media.setLayoutParams(new LinearLayout.LayoutParams(-1, full ? -1 : compactMediaHeight));
        }
        for (int i = 0; i < spec.buttons.size(); i++) {
            Map<String, Object> button = spec.buttons.get(i);
            if ("expand".equals(button.get("action"))) {
                String label = (String) button.get("label");
                buttonCells.get(i).setText(buttonText(button, full && label != null ? getContext().getString(R.string.minimize) : label));
                buttonCells.get(i).setContentDescription(buttonDescription(button));
            }
        }
        if (onExpandedChanged != null) onExpandedChanged.accept(full);
    }

    static void applyFill(GradientDrawable drawable, int[] colors, String surface, float width, float height) {
        String kind = SurfaceStyle.fillKind(surface);
        if (colors.length >= 2 && "radial".equals(kind)) {
            drawable.setGradientType(GradientDrawable.RADIAL_GRADIENT);
            drawable.setGradientCenter(.28f, .22f);
            drawable.setGradientRadius(Math.max(1f, Math.max(width, height) * .95f));
            drawable.setColors(colors);
        } else if (colors.length >= 2 && "left_right".equals(kind)) {
            drawable.setGradientType(GradientDrawable.LINEAR_GRADIENT);
            drawable.setOrientation(GradientDrawable.Orientation.LEFT_RIGHT);
            drawable.setColors(colors);
        } else if (colors.length >= 2 && "top_bottom".equals(kind)) {
            drawable.setGradientType(GradientDrawable.LINEAR_GRADIENT);
            drawable.setOrientation(GradientDrawable.Orientation.TOP_BOTTOM);
            drawable.setColors(colors);
        } else {
            drawable.setGradientType(GradientDrawable.LINEAR_GRADIENT);
            drawable.setColor(colors[0]);
        }
    }

    /** This card's page for the card that replaces it, or null when that one has to load its own. */
    WebPage takeWebPage(CardSpec next) {
        WebPage page = webPage;
        if (page == null || next.web == null || WebRules.reloads(spec.web, next.web)) return null;
        // Sending a card again is a fresh try for a page that failed.
        if (page.failed() && next != bound) return null;
        media.removeView(page);
        webPage = null;
        return page;
    }

    void setWebPage(WebPage page) {
        if (webPage != null) {
            webPage.removeView(webNote);
            media.removeView(webPage);
        }
        webPage = page;
        compactMediaHeight = page.enter(spec.web, webNote, this::fitWebPage);
        media.addView(page, new LayoutParams(-1, -1));
        page.expanded(full);
        if (!full && media.getParent() != null) media.setLayoutParams(new LinearLayout.LayoutParams(-1, compactMediaHeight));
    }

    private void fitWebPage() {
        compactMediaHeight = webPage.height();
        if (!full) media.setLayoutParams(new LinearLayout.LayoutParams(-1, compactMediaHeight));
        if (onGeometryChanged != null) onGeometryChanged.run();
    }

    /** Whether a web card has nothing but its page and buttons. Those start with the page. */
    static boolean bareWeb(CardSpec spec, Map<String, Object> style, int remaining) {
        return remaining == 0 && CardFrame.shouldHideWebHeader(spec.web != null,
                "ticker".equals(style.get("text_animation")) && spec.title.trim().isEmpty(), style.get("label"),
                spec.title, spec.message, spec.from, !spec.metrics.isEmpty());
    }

    WebPage webPage() { return webPage; }

    boolean hasWebPage() { return webPage != null; }

    boolean hasLiveWebPage() { return webPage != null && webPage.live(); }

    void liveWebPage(boolean on, java.util.function.BooleanSupplier stopped) { if (webPage != null) webPage.live(on, stopped); }

    void freezeWebPage() { if (webPage != null) webPage.freeze(); }

    void closeWebPage() { if (webPage != null) webPage.close(); }

    void freezeVideo() {
        if (webPage != null || still.getVisibility() == VISIBLE) return;
        Bitmap last = null;
        if (imageVideo != null && imageVideo.getParent() == media
                && imageVideo.getDrawable() instanceof android.graphics.drawable.BitmapDrawable) {
            last = ((android.graphics.drawable.BitmapDrawable) imageVideo.getDrawable()).getBitmap();
        } else if (videoTexture != null && videoTexture.isAvailable()) {
            int width = Math.min(640, videoTexture.getWidth());
            if (width > 0) {
                int height = Math.max(1, Math.round(width * (float) videoTexture.getHeight() / videoTexture.getWidth()));
                last = videoTexture.getBitmap(width, Math.min(640, height));
            }
        }
        if (last == null && (videoTexture == null || !videoTexture.isAvailable())) return;
        if (last != null) {
            removeCallbacks(expirePreview);
            if (snapshotTime != null) snapshotTime.setVisibility(GONE);
            stopAnimation();
            animatedPicture = null;
            picture.setImageBitmap(last);
            frameImage(picture, framing, full ? 1 : 0);
        }
        if (placeholder != null) placeholder.setVisibility(GONE);
        still.setVisibility(VISIBLE);
    }

    /** Whether showVideo last showed the Live label; stalled(false) restores it (PLAN-20261201-video-stall). */
    private boolean liveBadge;

    /** Keeps a healthy frame of the playing feed; it covers the feed if it stalls or fails. */
    void rememberFrame(Bitmap frame) {
        if (frame == null || seenTime == null) return;
        lastSeen = frame;
        lastSeenAt = System.currentTimeMillis() / 1000;
    }

    /** The live texture's frame, scaled down; null for a page player or before a frame. */
    Bitmap captureFrame() {
        if (videoTexture == null || !videoTexture.isAvailable() || videoTexture.getWidth() <= 0
                || videoTexture.getHeight() <= 0) return null;
        int width = Math.min(480, videoTexture.getWidth());
        int height = Math.max(1, Math.round(width * (float) videoTexture.getHeight() / videoTexture.getWidth()));
        return videoTexture.getBitmap(width, height);
    }

    /** Hides a stalled or failed feed's frozen frame: its last healthy frame and time, else a timestamped stale badge. */
    private void coverFeed() {
        if (lastSeen != null && seenTime != null) {
            removeCallbacks(expirePreview);
            if (snapshotTime != null) snapshotTime.setVisibility(GONE);
            stopAnimation();
            animatedPicture = null;
            picture.setImageBitmap(lastSeen);
            frameImage(picture, framing, full ? 1 : 0);
            if (placeholder != null) placeholder.setVisibility(GONE);
            seenTime.setText("Last seen · " + java.time.format.DateTimeFormatter.ofLocalizedTime(
                    java.time.format.FormatStyle.MEDIUM).withLocale(Locale.getDefault())
                    .withZone(java.time.ZoneId.systemDefault()).format(java.time.Instant.ofEpochSecond(lastSeenAt)));
            seenTime.setVisibility(VISIBLE);
            showingLastSeen = true;
        } else if (seenTime != null && spec.video != null) {
            if (staleAt == 0) staleAt = System.currentTimeMillis() / 1000;
            seenTime.setText("Stale · " + java.time.format.DateTimeFormatter.ofLocalizedTime(
                    java.time.format.FormatStyle.MEDIUM).withLocale(Locale.getDefault())
                    .withZone(java.time.ZoneId.systemDefault()).format(java.time.Instant.ofEpochSecond(staleAt)));
            seenTime.setVisibility(VISIBLE);
            showingLastSeen = true;
        }
        still.setVisibility(VISIBLE);
    }

    /** message: a failure caption, or while playing a corner label such as "Backup view" (empty for none). */
    void showVideo(boolean playing, boolean liveStream, String message) {
        backupShown = playing && !message.isEmpty() && backupBadge != null;
        if (backupBadge != null) {
            backupBadge.setText(backupShown ? message : "");
            backupBadge.setVisibility(backupShown ? VISIBLE : GONE);
        }
        if (backupShown) message = "";
        liveBadge = playing && liveStream;
        feedPlaying = playing;
        still.setVisibility(playing ? GONE : VISIBLE);
        if (playing) {
            staleAt = 0;
            showingLastSeen = false;
            if (seenTime != null) seenTime.setVisibility(GONE);
        } else if (lastSeen != null || !message.isEmpty()) coverFeed();
        if (outgoing != null) postOnAnimation(beginSwitch);
        if (live != null) live.setVisibility(playing && liveStream ? VISIBLE : INVISIBLE);
        reportVisibleImage();
        caption.setText(message);
        caption.setVisibility(message.isEmpty() ? GONE : VISIBLE);
        syncAnimation();
    }

    /** A started feed with no new frame: hide Live, cover the frozen frame with the last healthy one, say so. */
    void stalled(boolean on) { stalled(on, ""); }

    /** detail: why the last attempt failed (PlaybackFailure), kept under Reconnecting… until a frame plays. */
    void stalled(boolean on, String detail) {
        if (live != null) live.setVisibility(liveBadge && !on ? VISIBLE : INVISIBLE);
        String reconnecting = getContext().getString(R.string.reconnecting);
        caption.setText(on ? detail.isEmpty() ? reconnecting : reconnecting + "\n" + detail : "");
        caption.setVisibility(on ? VISIBLE : GONE);
        // The still's "Last seen" label takes the corner while stalled; the backup label returns with the feed.
        if (backupBadge != null) backupBadge.setVisibility(backupShown && !on ? VISIBLE : GONE);
        if (on) coverFeed();
        else if (feedPlaying) {
            still.setVisibility(GONE);
            showingLastSeen = false;
            if (seenTime != null) seenTime.setVisibility(GONE);
        }
        syncAnimation();
    }

    void buttonFocus(boolean owner, boolean paused) { buttonFocus(owner, paused, false); }

    void buttonFocus(boolean owner, boolean paused, boolean browsing) {
        if (spec.buttons.isEmpty()) return;
        canSelect = owner && !browsing;
        setHintVisible(owner && browsing);
        setControlsVisible(persistentIcons || (owner && !browsing) || paused);
        backHint.setVisibility(owner && !paused && !(cameraCard && hasDismiss) ? VISIBLE : GONE);
        pauseHint.setVisibility(paused ? VISIBLE : GONE);
        buttons.setAlpha(paused ? .5f : 1f);
        highlight();
    }

    /** Rings the camera that holds the open HUD's focus like a focused chip. The picture keeps its size. */
    void hudFocus(boolean on, Map<String, Object> chipLook) {
        String ring = SurfaceStyle.hudFocusRing(chipLook.get("focus_ring"));
        int width = !on ? 0 : SurfaceStyle.focusStrokePx(ring, screenHeight, Math.max(3, Math.round(.0036f * screenHeight)));
        int color = Color.parseColor((String) chipLook.get("chip_focus_border_color"));
        if (width == hudFocusWidth && color == hudFocusColor) return;
        hudFocusWidth = width;
        hudFocusColor = color;
        hudFocusRim = Math.max(2f, screenHeight * ("large".equals(ring) ? .0030f : .0020f));
        invalidate();
    }

    private void drawHudFocus(Canvas canvas, int w, int h) {
        hudFocusPaint.setStyle(Paint.Style.STROKE);
        float half = hudFocusWidth * .5f, inner = hudFocusWidth + hudFocusRim * .5f;
        hudFocusPaint.setStrokeWidth(hudFocusRim);
        hudFocusPaint.setColor(SurfaceStyle.focusBackingColor(hudFocusColor));
        canvas.drawRoundRect(inner, inner, w - inner, h - inner,
                Math.max(0f, frameRadius - inner), Math.max(0f, frameRadius - inner), hudFocusPaint);
        hudFocusPaint.setStrokeWidth(hudFocusWidth);
        hudFocusPaint.setColor(hudFocusColor);
        canvas.drawRoundRect(half, half, w - half, h - half,
                Math.max(0f, frameRadius - half), Math.max(0f, frameRadius - half), hudFocusPaint);
    }

    private int controlsSlide() { return Math.max(8, Math.round(screenHeight * .022f)); }

    private void setControlsVisible(boolean visible) {
        if (!overlayButtons || cameraControls == null || controlsVisible == visible) return;
        controlsVisible = visible;
        cameraControls.animate().cancel();
        cameraControls.setImportantForAccessibility(visible
                ? IMPORTANT_FOR_ACCESSIBILITY_AUTO : IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        float dy = visible ? 0f : controlsSlide();
        if (isLaidOut() && !morphing && android.animation.ValueAnimator.areAnimatorsEnabled()) {
            cameraControls.animate()
                    .alpha(visible ? 1f : 0f)
                    .translationY(dy)
                    .setDuration(visible ? 180 : 150)
                    .setInterpolator(visible
                            ? new android.view.animation.DecelerateInterpolator()
                            : new android.view.animation.AccelerateInterpolator())
                    .start();
        } else {
            cameraControls.setAlpha(visible ? 1f : 0f);
            cameraControls.setTranslationY(dy);
        }
    }

    private void setHintVisible(boolean visible) {
        if (monitorHint == null || hintVisible == visible) return;
        hintVisible = visible;
        monitorHint.animate().cancel();
        float dy = visible ? 0 : screenHeight * .004f;
        if (isLaidOut() && android.animation.ValueAnimator.areAnimatorsEnabled()
                && !"none".equals(spec.style.fields.get("transition_stream"))) {
            monitorHint.setVisibility(VISIBLE);
            monitorHint.animate().alpha(visible ? 1 : 0).translationY(dy).setDuration(140)
                    .withEndAction(() -> monitorHint.setVisibility(hintVisible ? VISIBLE : INVISIBLE)).start();
        } else {
            monitorHint.setAlpha(visible ? 1 : 0);
            monitorHint.setTranslationY(dy);
            monitorHint.setVisibility(visible ? VISIBLE : INVISIBLE);
        }
    }

    boolean isSwitching() { return outgoing != null; }

    // Both pages move inside the same window. Buttons, clipping, border and shadow stay anchored.
    void switchFrom(CardView previous, int direction, Runnable finished) {
        String effect = (String)spec.style.fields.get("transition_stream");
        if ("none".equals(effect) || !android.animation.ValueAnimator.areAnimatorsEnabled()) return;
        outgoing = new FrameLayout(getContext());
        outgoing.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        View[] parts = previous.headerHidden ? new View[]{previous.media} : new View[]{previous.media, previous.copy};
        for (View part : parts) {
            if (part.getParent() == null) continue;
            int x = part.getLeft(), y = part.getTop();
            LayoutParams lp = new LayoutParams(part.getWidth(),part.getHeight(),Gravity.LEFT | Gravity.TOP);
            lp.leftMargin = x;
            lp.topMargin = y;
            ((android.view.ViewGroup) part.getParent()).removeView(part);
            outgoing.addView(part,lp);
        }
        addView(outgoing,0,new LayoutParams(-1,-1));
        boolean slide = "slide".equals(effect);
        int distance = slide ? direction * previous.getWidth() : 0;
        applySwitch(0,distance,slide);
        switchMotion = android.animation.ValueAnimator.ofFloat(0,1);
        switchMotion.setDuration(220);
        switchMotion.setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator());
        switchMotion.addUpdateListener(a -> applySwitch((float)a.getAnimatedValue(),distance,slide));
        switchMotion.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator a) {
                endSwitch();
                finished.run();
            }
        });
        // Allow the new surface to attach and produce a frame before spending the animation budget.
        // A slow/offline camera still reveals its own loading or unavailable state promptly.
        postDelayed(beginSwitch,250);
    }

    private void applySwitch(float fraction, int distance, boolean slide) {
        outgoing.setTranslationX(-distance * fraction);
        outgoing.setAlpha(slide ? 1 : 1-fraction);
        float incomingX = distance*(1-fraction);
        if (!headerHidden) copy.setTranslationX(incomingX);
        media.setTranslationX(incomingX);
        if (!slide) {
            if (!headerHidden) copy.setAlpha(full || (briefHeader && briefDismissed) ? 0 : fraction);
            media.setAlpha(fraction);
        }
    }

    private void endSwitch() {
        removeCallbacks(beginSwitch);
        if (switchMotion != null) {
            switchMotion.removeAllListeners();
            switchMotion.removeAllUpdateListeners();
            switchMotion.cancel();
            switchMotion = null;
        }
        if (outgoing != null) {
            removeView(outgoing);
            outgoing = null;
            if (!headerHidden) copy.setTranslationX(0);
            media.setTranslationX(0);
            media.setAlpha(1);
            if (!headerHidden) copy.setAlpha(full || (briefHeader && briefDismissed) ? 0 : 1);
        }
    }

    int nextButton(int key) {
        return ButtonGrid.next(buttonCells.size(), selected, key, getLayoutDirection() == LAYOUT_DIRECTION_RTL);
    }

    boolean selectedIsEvent() {
        return selected >= 0 && selected < spec.buttons.size() && "event".equals(spec.buttons.get(selected).get("action"));
    }

    // Draw on the same cell so feedback never changes measurement or selection.
    void markPressed(int index) { markButton(index, false); }
    void markConfirmed(int index) { markButton(index, true); }

    void showReply(SharedReply.Label label) {
        if (label == null) return;
        String status;
        switch (label.phase) {
            case CHECKING: status = getContext().getString(R.string.reply_check); break;
            case REPLYING: status = getContext().getString(R.string.reply_in_progress); break;
            case HANDLED: status = getContext().getString(R.string.reply_done); break;
            case UNCONFIRMED: status = getContext().getString(R.string.reply_unknown); break;
            case PEER_REPLYING:
            case PEER_ANSWERED:
                String room = "Another TV".equals(label.room) ? getContext().getString(R.string.other_tv) : label.room;
                status = getContext().getString(label.phase == SharedReply.Phase.PEER_REPLYING
                        ? R.string.room_replying : R.string.room_answered, room);
                break;
            default: throw new AssertionError(label.phase);
        }
        buttons.setVisibility(INVISIBLE);
        if (cameraControls != null) cameraControls.setVisibility(INVISIBLE);
        if (monitorHint != null) monitorHint.setVisibility(GONE);
        if (replyHint == null) {
            int pad = Math.max(6, screenHeight / 80);
            replyHint = new TextView(getContext());
            replyHint.setGravity(Gravity.CENTER);
            replyHint.setTextSize(TypedValue.COMPLEX_UNIT_PX, Math.max(14, screenHeight * .024f));
            replyHint.setMaxLines(3);
            replyHint.setTextColor(Color.WHITE);
            replyHint.setPadding(pad * 2, pad, pad * 2, pad);
            replyHint.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
            GradientDrawable surface = new GradientDrawable();
            surface.setColor(0xf21a222d);
            surface.setCornerRadius(pad * 1.4f);
            replyHint.setBackground(surface);
            LayoutParams position = new LayoutParams(-2, -2, Gravity.CENTER);
            position.setMargins(pad, 0, pad, 0);
            addView(replyHint, position);
        }
        if (!status.contentEquals(replyHint.getText())) replyHint.setText(status);
    }

    private void markButton(int index, boolean confirmed) {
        clearPressMark();
        pressedCell = buttonCells.get(index);
        pressedDescription = pressedCell.getContentDescription();
        pressedCell.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        pressedCell.setContentDescription(getContext().getString(
                confirmed ? R.string.ha_confirmed : R.string.pressed, pressedDescription));
        pressedCell.setForeground(new PressMark(confirmed));
        postDelayed(clearPressed, confirmed ? 1500 : 750);
    }

    private void clearPressMark() {
        removeCallbacks(clearPressed);
        if (pressedCell == null) return;
        pressedCell.setForeground(null);
        pressedCell.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_NONE);
        pressedCell.setContentDescription(pressedDescription);
        pressedCell = null;
    }

    private static final class PressMark extends Drawable {
        private final boolean confirmed;
        PressMark(boolean confirmed) { this.confirmed = confirmed; }
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        @Override public void draw(Canvas canvas) {
            android.graphics.Rect box = getBounds();
            float x = box.exactCenterX(), y = box.exactCenterY();
            float radius = Math.min(box.width(), box.height()) * .43f;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.WHITE);
            canvas.drawCircle(x, y, radius, paint);
            paint.setColor(confirmed ? 0xff00604d : 0xff204674);
            canvas.drawCircle(x, y, radius * .88f, paint);
            paint.setColor(Color.WHITE);
            paint.setStrokeWidth(Math.max(2, radius * .16f));
            paint.setStrokeCap(Paint.Cap.ROUND);
            if (!confirmed) {
                canvas.drawLine(x-radius*.46f, y, x+radius*.44f, y, paint);
                canvas.drawLine(x+radius*.06f, y-radius*.38f, x+radius*.44f, y, paint);
                canvas.drawLine(x+radius*.06f, y+radius*.38f, x+radius*.44f, y, paint);
                return;
            }
            canvas.drawLine(x-radius*.47f, y, x-radius*.14f, y+radius*.34f, paint);
            canvas.drawLine(x-radius*.14f, y+radius*.34f, x+radius*.47f, y-radius*.33f, paint);
        }
        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(android.graphics.ColorFilter filter) { paint.setColorFilter(filter); }
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }

    android.graphics.Rect buttonBounds(int index) {
        View button = buttonCells.get(index);
        android.graphics.Rect bounds = new android.graphics.Rect();
        if (!button.isShown() || !button.getLocalVisibleRect(bounds)) return null;
        int[] location = new int[2];
        button.getLocationOnScreen(location);
        bounds.offset(location[0], location[1]);
        return bounds;
    }

    void selectButton(int index) {
        selected = index;
        if (cameraControls != null) cameraControls.reveal(buttonCells.get(selected));
        highlight();
    }

    int selected() { return selected; }

    /** Select the outer button reached by pressing key toward this card from beside it. */
    void selectEdge(int key) {
        int count = buttonCells.size();
        if (count == 0) return;
        selectButton(ButtonGrid.edge(count, selected, key, getLayoutDirection() == LAYOUT_DIRECTION_RTL));
    }

    /** The selected button's id, so a same-ID replacement can select the same button again. */
    String selectedButtonId() {
        return selected >= 0 && selected < spec.buttons.size() ? (String) spec.buttons.get(selected).get("id") : null;
    }

    void selectButtonId(String id) {
        for (int i = 0; i < spec.buttons.size(); i++)
            if (spec.buttons.get(i).get("id").equals(id)) { selectButton(i); return; }
    }

    private TextView addCornerBadge(FrameLayout parent, String text, float sizePx, int pad, int gravity, boolean overlayHeader) {
        TextView badge = label(text, sizePx, true);
        badge.setTextColor(Color.WHITE);
        badge.setBackgroundColor(0xcc151515);
        badge.setPadding(pad / 2, pad / 4, pad / 2, pad / 4);
        badge.setVisibility(GONE);
        LayoutParams position = new LayoutParams(-2, -2, gravity);
        if (overlayHeader) position.bottomMargin = pad / 2;
        else position.topMargin = pad / 2;
        position.setMarginStart(pad / 2);
        parent.addView(badge, position);
        return badge;
    }

    private String buttonDescription(Map<String, Object> button) {
        if ("expand".equals(button.get("action"))) {
            if (full) return getContext().getString(R.string.minimize);
            return (String) button.getOrDefault("label", getContext().getString(R.string.expand));
        }
        return (String) button.getOrDefault("label", "dismiss".equals(button.get("action")) ? getContext().getString(R.string.dismiss) : button.get("id"));
    }

    /** A button's text: its icon glyph (mdi or emoji) before its label; either part may be absent. */
    private CharSequence buttonText(Map<String, Object> button, String label) {
        android.text.SpannableStringBuilder text = new android.text.SpannableStringBuilder();
        Object icon = button.get("icon");
        if (icon instanceof String) {
            String name = ButtonGrid.icon((String) icon, (String) button.get("action"), full);
            if (Mdi.known(name)) {
                text.append(Mdi.glyph(name));
                text.setSpan(new Glyph(getContext().getResources().getFont(R.font.mdi)), 0, text.length(),
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else text.append(name.substring(6));
            float scale = Typography.buttonGlyphScale(spec.style.fields, label != null);
            text.setSpan(new android.text.style.RelativeSizeSpan(scale), 0, text.length(),
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (label != null) text.append("  ");
        }
        if (label != null) text.append(label);
        return text;
    }

    /** Draws a span in another typeface; TypefaceSpan(Typeface) needs API 28. */
    private static final class Glyph extends android.text.style.MetricAffectingSpan {
        private Typeface face;
        Glyph(Typeface face) { this.face = face; }
        @Override public void updateDrawState(android.text.TextPaint paint) { paint.setTypeface(face); }
        @Override public void updateMeasureState(android.text.TextPaint paint) { paint.setTypeface(face); }
    }

    // Stroke only the glyph. A transparent icon must remain transparent
    // around its edges, even over a moving scene with the same colors.
    private void traceIcon(Canvas canvas, TextView button) {
        android.text.Layout layout = button.getLayout();
        if (layout == null) return;
        android.text.TextPaint paint = layout.getPaint();
        int color = paint.getColor();
        Paint.Style style = paint.getStyle();
        float width = paint.getStrokeWidth();
        Paint.Join join = paint.getStrokeJoin();
        int saved = canvas.save();
        try {
            int ink = button.getCurrentTextColor();
            paint.setColor(Style.scaleAlpha(SurfaceStyle.isLight(ink) ? 0xe6000000 : 0xe6ffffff, Color.alpha(ink)));
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(2, screenHeight*.003f));
            paint.setStrokeJoin(Paint.Join.ROUND);
            canvas.translate(button.getCompoundPaddingLeft() - button.getScrollX(),
                    button.getTotalPaddingTop() - button.getScrollY());
            layout.draw(canvas);
        } finally {
            paint.setColor(color);
            paint.setStyle(style);
            paint.setStrokeWidth(width);
            paint.setStrokeJoin(join);
            canvas.restoreToCount(saved);
        }
    }

    private void iconContrast(TextView button, boolean selected) {
        if (selected) {
            button.setShadowLayer(0, 0, 0, Color.TRANSPARENT);
        } else {
            int ink = button.getCurrentTextColor();
            int shadow = SurfaceStyle.isLight(ink) ? Color.BLACK : Color.WHITE;
            button.setShadowLayer(Math.max(2, screenHeight*.0037f), 0, 0,
                    Style.scaleAlpha(shadow, Color.alpha(ink)));
        }
    }

    private void cancelButtonFocusAnim() {
        if (buttonFocusAnim != null) {
            buttonFocusAnim.removeAllListeners();
            buttonFocusAnim.removeAllUpdateListeners();
            buttonFocusAnim.cancel();
            buttonFocusAnim = null;
        }
        if (buttonFocusTarget != null) {
            float rest = (!compactIcons && !"normal".equals(focusRing) && buttonFocusTarget.isSelected())
                    ? SurfaceStyle.focusScale(focusRing, false) : 1f;
            buttonFocusTarget.setScaleX(rest);
            buttonFocusTarget.setScaleY(rest);
            buttonFocusTarget = null;
        }
    }

    private void highlight() {
        boolean ready = isAttachedToWindow() && isLaidOut();
        boolean reduced = !android.animation.ValueAnimator.areAnimatorsEnabled();
        int actionMs = LookMotif.cardActionMotionDurationMs(cardStyle, reduced);
        for (int i = 0; i < buttonCells.size(); i++) {
            TextView button = buttonCells.get(i);
            boolean lit = canSelect && selected == i;
            if (button.isSelected() == lit) continue;
            button.setSelected(lit);
            if (exposedIcons) iconContrast(button, lit);
            float targetScale = (!compactIcons && !"normal".equals(focusRing) && lit)
                    ? SurfaceStyle.focusScale(focusRing, false) : 1f;
            if (button == buttonFocusTarget && !lit) {
                cancelButtonFocusAnim();
            }
            if (lit && ready && !compactIcons && actionMs > 0) {
                cancelButtonFocusAnim();
                buttonFocusTarget = button;
                final TextView target = button;
                final float endScale = targetScale;
                android.animation.ValueAnimator anim = android.animation.ValueAnimator.ofFloat(0f, 1f);
                anim.setDuration(actionMs);
                anim.setInterpolator(new android.view.animation.LinearInterpolator());
                anim.addUpdateListener(a -> {
                    float sc = endScale * LookMotif.evaluateCardActionScale((float) a.getAnimatedValue());
                    target.setScaleX(sc);
                    target.setScaleY(sc);
                });
                anim.addListener(new android.animation.AnimatorListenerAdapter() {
                    @Override public void onAnimationEnd(android.animation.Animator animation) {
                        if (buttonFocusAnim == animation) {
                            buttonFocusAnim = null;
                            buttonFocusTarget = null;
                            target.setScaleX(endScale);
                            target.setScaleY(endScale);
                        }
                    }
                });
                buttonFocusAnim = anim;
                float startScale = endScale * LookMotif.evaluateCardActionScale(0f);
                target.setScaleX(startScale);
                target.setScaleY(startScale);
                anim.start();
            } else if (!compactIcons) {
                button.setScaleX(targetScale);
                button.setScaleY(targetScale);
            }
        }
    }

    @Override protected void onDetachedFromWindow() {
        shape.lightVisible(false);
        clearPressMark();
        cancelButtonFocusAnim();
        removeCallbacks(expirePreview);
        removeCallbacks(hideBrief);
        removeCallbacks(liveTick);
        endSwitch();
        copy.animate().cancel();
        if (monitorHint != null) monitorHint.animate().cancel();
        if (cameraControls != null) cameraControls.animate().cancel();
        if (progressMotion != null) {
            progressMotion.cancel();
            progressMotion = null;
        }
        stopAnimation();
        super.onDetachedFromWindow();
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (snapshotTime != null && snapshotTime.getVisibility() == VISIBLE) schedulePreviewExpiry();
        if (briefHeader && !briefDismissed) {
            removeCallbacks(hideBrief);
            postDelayed(hideBrief, 3000);
        }
        if (progressBar != null && progressTotalMs > 0) startProgress();
        syncAnimation();
        tickLive();
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        syncAnimation();
        tickLive();
    }

    @Override protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        syncAnimation();
        tickLive();
    }

    private boolean live(String template) { return spec.liveText && LiveText.uses(template); }

    private void live(TextView view, String template, int maxLines) {
        if (live(template)) liveLabels.add(new LiveLabel(view, maxLines, fill -> fill.apply(template)));
    }

    /** The time as Android shows it, with the TV's own 12 or 24 hour setting. */
    private String clock() {
        Context context = getContext();
        java.util.Locale locale = getResources().getConfiguration().getLocales().get(0);
        String pattern = android.text.format.DateFormat.getBestDateTimePattern(locale,
                android.text.format.DateFormat.is24HourFormat(context) ? "Hm" : "hm");
        return android.text.format.DateFormat.format(pattern, new java.util.Date()).toString();
    }

    /** The countdown's end in ms. The card's own end moves when it is held or gets more time. */
    private Long liveEnd() {
        return LiveText.end(spec.countdownUntil, entry.deadline == Long.MAX_VALUE ? null
                : (Long) Math.max(entry.deadline, entry.audioHoldUntil));
    }

    private Long secondsLeft() { return LiveText.seconds(System.currentTimeMillis(), liveEnd()); }

    private void showLive() {
        if (liveLabels.isEmpty() && liveCells.isEmpty()) return;
        String clock = clock();
        Long left = secondsLeft();
        for (LiveLabel label : liveLabels) label.show(clock, left);
        if (liveCells.isEmpty()) return;
        // Right-aligned in its cells, so 9:59 keeps the colon where 10:00 had it.
        String title = LiveText.render(displayTitle, padded(clock, cellsClock),
                padded(LiveText.remaining(left), cellsRemaining)).toUpperCase(Locale.ROOT);
        for (int i = 0; i < liveCells.size(); i++) {
            String cell = i < title.length() ? title.substring(i, i + 1) : " ";
            if (!cell.contentEquals(liveCells.get(i).getText())) liveCells.get(i).setText(cell);
        }
    }

    private static String padded(String text, int length) {
        StringBuilder out = new StringBuilder();
        for (int i = text.length(); i < length; i++) out.append(' ');
        return out.append(text).toString();
    }

    /** Runs only while the card can be seen and one of its texts has a token. */
    private void tickLive() {
        if (liveTick == null || liveLabels == null || liveCells == null) return;  // View's constructor
        removeCallbacks(liveTick);
        if (liveLabels.isEmpty() && liveCells.isEmpty() || !isAttachedToWindow()
                || getWindowVisibility() != VISIBLE || getVisibility() != VISIBLE) return;
        showLive();
        postDelayed(liveTick, LiveText.next(System.currentTimeMillis(), liveEnd(),
                (displayTitle + spec.message).contains(LiveText.REMAINING)));
    }

    private void hideBriefHeader() {
        briefDismissed = true;
        if (!full && !morphing) {
            if (android.animation.ValueAnimator.areAnimatorsEnabled()) copy.animate().alpha(0f).setDuration(300).start();
            else copy.setAlpha(0f);
        }
    }

    private void startProgress() {
        if (progressMotion != null) progressMotion.cancel();
        long now = System.currentTimeMillis();
        long remaining = progressDeadline == Long.MAX_VALUE || progressDeadline <= now
                ? progressTotalMs : Math.min(progressTotalMs, progressDeadline - now);
        float start = Math.max(0f, Math.min(1f, (float) remaining / progressTotalMs));
        progressBar.setScaleX(start);
        if (!android.animation.ValueAnimator.areAnimatorsEnabled()) return;
        progressMotion = android.animation.ValueAnimator.ofFloat(start, 0f);
        progressMotion.setDuration(remaining);
        progressMotion.setInterpolator(new android.view.animation.LinearInterpolator());
        progressMotion.addUpdateListener(a -> progressBar.setScaleX((float) a.getAnimatedValue()));
        progressMotion.start();
    }

    private void schedulePreviewExpiry() {
        removeCallbacks(expirePreview);
        long remaining = (spec.previewTimestamp + CardSpec.PREVIEW_AGE_SECONDS + 1)*1000 - System.currentTimeMillis();
        if (remaining <= 0) expirePreview();
        else postDelayed(expirePreview, remaining);
    }

    private void expirePreview() {
        if (showingLastSeen) return; // the still shows the feed's own last frame, not the preview
        imagePending = false;
        stopAnimation();
        animatedPicture = null;
        picture.setImageDrawable(null);
        snapshotTime.setVisibility(GONE);
        if (placeholder != null) placeholder.setVisibility(VISIBLE);
    }

    private void stopAnimation() {
        if (animatedPicture != null && animatedPicture.isRunning()) animatedPicture.stop();
    }

    private void syncLight() {
        // View may receive an early visibility callback in the superclass constructor.
        if (shape == null) return;
        // No exposed surface behind a full-bleed feed with floating controls.
        boolean covered = cameraCard && (headerHidden || overlayHeader)
                && (cameraControls == null || overlayButtons);
        shape.lightVisible(!covered && !full && !animationPaused && isAttachedToWindow()
                && getWindowVisibility() == VISIBLE && isShown());
    }

    private void syncAnimation() {
        syncLight();
        if (animatedPicture == null) return;
        boolean active = !animationPaused && isAttachedToWindow()
                && getWindowVisibility() == VISIBLE && getVisibility() == VISIBLE
                && still.getVisibility() == VISIBLE;
        if (active) {
            if (!animatedPicture.isRunning()) animatedPicture.start();
        } else if (animatedPicture.isRunning()) {
            animatedPicture.stop();
        }
    }

    void pauseAnimation() {
        animationPaused = true;
        syncLight();
        stopAnimation();
    }

    private boolean preparePicture() {
        if (outgoing != null) postOnAnimation(beginSwitch);
        if (snapshotTime != null) {
            long now = System.currentTimeMillis();
            if (!CardSpec.freshPreview(spec.previewTimestamp, now / 1000)) return false;
            snapshotTime.setVisibility(VISIBLE);
            schedulePreviewExpiry();
        }
        imagePending = true;
        return true;
    }

    private void finishPicture(int width, int height) {
        if (placeholder != null) placeholder.setVisibility(GONE);
        int w = Math.max(1, width), h = Math.max(1, height);
        if (cameraCard && videoAspect == 0) fitCamera((float) w / h);
        if (cameraCard) {
            media.setVisibility(VISIBLE);
            reportVisibleImage();
            return;
        }
        if (sideImage && !full) {
            media.setVisibility(VISIBLE);
            mediaResized = true;
            media.requestLayout();
            reportVisibleImage();
            return;
        }
        compactMediaHeight = Math.min(screenHeight / 2, Math.max(1,
                Math.round(compactWidth * (float) h / w)));
        if (!full) media.getLayoutParams().height = compactMediaHeight;
        media.setVisibility(VISIBLE);
        mediaResized = true;
        media.requestLayout();
        reportVisibleImage();
    }

    void picture(Bitmap bitmap) {
        if (!preparePicture()) return;
        stopAnimation();
        animatedPicture = null;
        picture.setImageBitmap(bitmap);
        frameImage(picture, framing, full ? 1 : 0);
        finishPicture(bitmap.getWidth(), bitmap.getHeight());
    }

    void picture(Drawable drawable, int intrinsicW, int intrinsicH) {
        if (!preparePicture()) return;
        stopAnimation();
        animatedPicture = drawable instanceof android.graphics.drawable.Animatable
                ? (android.graphics.drawable.Animatable) drawable : null;
        animationPaused = false;
        picture.setImageDrawable(drawable);
        finishPicture(intrinsicW, intrinsicH);
        syncAnimation();
    }

    private void reportVisibleImage() {
        if (imagePending && still.getVisibility() == VISIBLE) {
            imagePending = false;
            imageShown.run();
        }
    }

    // Update the existing views without restarting media, button feedback or timers.
    void fontsReady() {
        for (Runnable update : fontUpdates) update.run();
        for (LiveLabel label : liveLabels) label.reserve();
    }

    private void applyFace(TextView view, Typography type) {
        view.setTypeface(Fonts.face(type.font, type.weight));
        if (type.watchFont()) fontUpdates.add(() -> {
            Typeface ready = Fonts.face(type.font, type.weight);
            if (!ready.equals(view.getTypeface())) view.setTypeface(ready);
        });
    }

    private TextView label(String value, float size, boolean bold) {
        return label(new TextView(getContext()), value, size, new Typography(spec.style.fields, bold));
    }

    private TextView label(TextView t, String value, float size, Typography type) {
        t.setText(value);
        t.setTextColor(textColor);
        if ("text".equals(layout)) t.setShadowLayer(.004f * screenHeight, 0, .001f * screenHeight, 0xE6000000);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, type.size(size));
        applyFace(t, type);
        return t;
    }
}
