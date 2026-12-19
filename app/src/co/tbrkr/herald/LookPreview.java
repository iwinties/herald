package co.tbrkr.herald;

import android.content.Context;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** A scaled TV scene. Both sizes contain the actual card and its decoration. */
final class LookPreview extends FrameLayout {
    private final FrameLayout stage;
    private final int screenWidth, screenHeight;
    private final boolean thumbnail;
    private final CardView card;
    private final CardMotion.Frame compact;
    private CardMotion.Frame current;
    private boolean expanded;
    private ChipBar controls, statusBar;
    private Runnable shiftFocus, dimLights;
    private Map<String, ChipLayout.Group> samples;
    private int selected;
    private android.animation.ValueAnimator animation;

    LookPreview(Context context, CardSpec spec, boolean thumbnail) {
        super(context);
        this.thumbnail = thumbnail;
        DisplayMetrics screen = getResources().getDisplayMetrics();
        screenWidth = screen.widthPixels;
        screenHeight = screen.heightPixels;
        stage = new FrameLayout(context);
        stage.setPivotX(0);
        stage.setPivotY(0);
        stage.setBackgroundResource(R.drawable.look_scene);
        int backdrop = (int)spec.style.fields.get("backdrop_opacity");
        if (backdrop > 0) {
            View tint = new View(context);
            tint.setBackgroundColor(android.graphics.Color.parseColor((String)spec.style.fields.get("backdrop_color")));
            tint.setAlpha(backdrop / 100f);
            stage.addView(tint, new LayoutParams(-1,-1));
        }
        String glowMode = SurfaceStyle.edgeGlowMode((String) spec.style.fields.get("layout"),
                (String) spec.style.fields.get("edge_glow"));
        EdgeGlowOverlay.GlowView glow = null;
        if (!"none".equals(glowMode)) {
            glow = new EdgeGlowOverlay.GlowView(context);
            glow.setAlpha(EdgeGlowOverlay.MAX_WINDOW_ALPHA);
            stage.addView(glow, new LayoutParams(-1, -1));
        }
        addView(stage, new LayoutParams(screenWidth, screenHeight, Gravity.TOP | Gravity.LEFT));

        CardBoard.Entry entry = new CardBoard.Entry(spec, 0, 0, 0);
        expanded = entry.expanded;
        entry.expanded = false;
        card = new CardView(context, entry,
                screenWidth, screenHeight, "General", null, () -> {});
        boolean wrap = "pill".equals(card.layout) && !"full".equals(spec.style.fields.get("size"));
        card.measure(MeasureSpec.makeMeasureSpec(card.width, wrap ? MeasureSpec.AT_MOST : MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(screenHeight, MeasureSpec.AT_MOST));
        int w = card.getMeasuredWidth(), h = card.getMeasuredHeight();
        int[][] origin = new int[1][2];
        int[] edge = card.insets;
        CardFrame.place(card.placement, screenWidth, screenHeight, new int[][]{{w,h}},
                new boolean[]{w == screenWidth}, 0, new int[][]{edge}, origin, new int[]{(int)spec.style.fields.get("edge_margin")});
        int x = origin[0][0], y = origin[0][1];
        if (glow != null) glow.configure(PassiveOverlay.glowDepths(glowMode, screenWidth, screenHeight,
                        java.util.List.of(new int[]{x, y, x + w, y + h})), screenWidth, screenHeight, 0, 0,
                android.graphics.Color.parseColor((String) spec.style.fields.get("accent")));
        place(card.decoration, x - edge[0], y - edge[1], w + edge[0] + edge[2], h + edge[1] + edge[3]);
        place(card, x, y, w, h);
        compact = new CardMotion.Frame(x,y,w,h,1,0);
        current = compact;
        if (expanded) {
            card.setExpanded(true,screenWidth);
            apply(restingFrame());
        }
    }

    private void apply(CardMotion.Frame frame) {
        current = frame;
        int[] e = card.insets;
        int w = Math.round(frame.width), h = Math.round(frame.height);
        bounds(card,frame.x,frame.y,w,h);
        bounds(card.decoration,frame.x-e[0],frame.y-e[1],w+e[0]+e[2],h+e[1]+e[3]);
        card.presentation(frame.full);
        card.setAlpha(frame.opacity);
        card.decoration.setAlpha(frame.opacity);
    }
    private void bounds(View v,float x,float y,int width,int height) {
        LayoutParams lp = (LayoutParams)v.getLayoutParams();
        lp.leftMargin = Math.round(x); lp.topMargin = Math.round(y);
        lp.width = Math.max(1,width); lp.height = Math.max(1,height);
        v.setLayoutParams(lp);
    }
    private void cancel() {
        if (animation != null) {
            animation.removeAllListeners(); animation.removeAllUpdateListeners(); animation.cancel();
            animation = null;
        }
        card.attentionGlow(0);
    }
    private void play(int ms, android.animation.TimeInterpolator curve, java.util.function.Consumer<Float> frame, Runnable end) {
        cancel();
        if (ms == 0 || !android.animation.ValueAnimator.areAnimatorsEnabled()) { frame.accept(1f); end.run(); return; }
        animation = android.animation.ValueAnimator.ofFloat(0,1);
        animation.setDuration(ms); animation.setInterpolator(curve);
        animation.addUpdateListener(a -> frame.accept((float)a.getAnimatedValue()));
        animation.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator a) { end.run(); }
        });
        frame.accept(0f); animation.start();
    }
    boolean isExpanded() { return expanded; }
    private CardMotion.Frame restingFrame() {
        return expanded ? new CardMotion.Frame(0,0,screenWidth,screenHeight,1,1) : compact;
    }
    void arrive() {
        CardMotion.Frame target = restingFrame();
        String kind = (String)card.spec.style.fields.get("transition_in");
        CardMotion.Frame start = CardMotion.edge(target,kind,true,card.placement.startsWith("bottom"));
        play("none".equals(kind) ? 0 : 250,new android.view.animation.DecelerateInterpolator(),
                t -> apply(start.toward(target,t)),this::attention);
    }
    private void attention() {
        CardMotion.Frame target = restingFrame();
        String kind = (String)card.spec.style.fields.get("attention_animation");
        if ("none".equals(kind)) return;
        int ms = "double_pulse".equals(kind) ? 740 : "glow".equals(kind) ? 650 : "nudge".equals(kind) ? 360 : 450;
        play(ms,new android.view.animation.LinearInterpolator(),t -> {
            float wave = (float)Math.pow(Math.sin(Math.PI*t*("double_pulse".equals(kind) ? 2 : 1)),2);
            if ("glow".equals(kind)) card.attentionGlow(wave);
            else apply("nudge".equals(kind) ? target.transformed(target.width*.006f*wave,0,1,1)
                    : target.transformed(0,0,1+.025f*wave,1));
        },() -> apply(target));
    }
    boolean toggleSize() {
        expanded = !expanded;
        card.setExpanded(expanded,screenWidth);
        CardMotion.Frame start = current;
        CardMotion.Frame target = restingFrame();
        String kind = (String)card.spec.style.fields.get(expanded ? "transition_expand" : "transition_minimize");
        play("none".equals(kind) ? 0 : 300,new android.view.animation.AccelerateDecelerateInterpolator(),
                t -> apply(CardMotion.resize(start,target,kind,t)),() -> apply(target));
        return expanded;
    }
    void leave(Runnable end) {
        String kind = (String)card.spec.style.fields.get("transition_out");
        CardMotion.Frame start = current, target = CardMotion.edge(start,kind,false,card.placement.startsWith("bottom"));
        play("none".equals(kind) ? 0 : 180,new android.view.animation.AccelerateInterpolator(),t -> apply(start.toward(target,t)),end);
    }
    @Override protected void onDetachedFromWindow() {
        if (shiftFocus != null) removeCallbacks(shiftFocus);
        if (dimLights != null) removeCallbacks(dimLights);
        cancel();
        super.onDetachedFromWindow();
    }

    boolean bannerAtTop() {
        return compact.y + compact.height / 2f >= screenHeight / 2f;
    }

    // Reuse the receiver's own views. These rows exist only while the preview is
    // open. They carry no callable action and never enter the service's ChipBoard.
    void showSamples(Look look) { showSamples(look, false); }

    void showTour(Look look) { showSamples(look, true); }

    private void showSamples(Look look, boolean tour) {
        if (thumbnail || expanded) return;
        Settings scene = Settings.forLookPreview(look);
        List<Map<String, Object>> rows = new ArrayList<>();
        int inset = Math.round(.046f * screenHeight);
        int corner = bannerAtTop() ? Gravity.TOP : Gravity.BOTTOM;
        if (!tour && !LookMotif.isActive(look.style)) {
            String[] labels = { "Washer done", "Dryer done", "Dishwasher done" };
            String[] icons = { "mdi:washing-machine", "mdi:tumble-dryer", "mdi:dishwasher" };
            for (int i = 0; i < labels.length; i++) {
                // Inherit display.chip_look, as a normal reminder does.
                rows.add(Json.fields("id", "preview" + i, "color", "#FFB300",
                        "icon", icons[i], "text", labels[i], "variant", "chip",
                        "button", Json.fields("label", i == 1 ? "Dryer emptied" : "Dismiss")));
            }
            samples = ChipLayout.groups(rows, "top_left");
            selected = 1;
            controls = addSample(scene, samples.get("top_left"), "top_left", screenWidth - 2 * inset,
                    Gravity.CENTER_HORIZONTAL | corner, inset);
            controls.highlight("preview1");
            return;
        }
        String[] icons = { "mdi:lightbulb", "mdi:blinds", "mdi:fan", "mdi:speaker" };
        String[] labels = { "Lamps", "Shades", "Fan", "Sound" };
        String[] values = { "70%", "Open", "Off", "35%" };
        for (int i = 0; i < labels.length; i++) {
            Map<String, Object> row = Json.fields("id", "preview" + i, "look", look.id, "color", "#4FC3F7",
                    "icon", icons[i], "text", labels[i], "sublabel", values[i], "variant", "quick_control",
                    "state", i == 2 ? "off" : "on", "kind", "control", "indicator", "state");
            if (i == 0 || i == 3) row.put("meter", Json.fields("value", i == 0 ? 70 : 35, "unit", "%"));
            rows.add(row);
        }
        samples = ChipLayout.groups(rows, "bottom_left");
        Map<String, Object> status = Json.fields("id", "status", "kind", "status", "look", look.id,
                "variant", "chip", "icon", icons[0], "text", labels[0], "sublabel", values[0],
                "color", "#4FC3F7", "meter", Json.fields("value", 70, "unit", "%"));
        ChipLayout.Group group = ChipLayout.groups(java.util.Collections.singletonList(status), "top_left").get("top_left");
        int side = compact.x + compact.width / 2f >= screenWidth / 2f ? Gravity.LEFT : Gravity.RIGHT;
        int space = Math.round(screenWidth * .54f);
        controls = addSample(scene, samples.get("bottom_left"), "bottom_left", space, side | Gravity.CENTER_VERTICAL, inset);
        controls.highlight("preview0");
        statusBar = addSample(scene, group, "top_left", space, (side == Gravity.LEFT ? Gravity.RIGHT : Gravity.LEFT) | corner, inset);
        if (tour && android.animation.ValueAnimator.areAnimatorsEnabled() && !"still".equals(look.style.get("motif_motion"))) {
            shiftFocus = () -> controls.highlight("preview1");
            dimLights = () -> {
                for (Map<String, Object> row : java.util.Arrays.asList(rows.get(0), status)) {
                    row.put("sublabel", "15%");
                    row.put("meter", Json.fields("value", 15, "unit", "%"));
                }
                controls.render(samples.get("bottom_left"), scene, null, new ChipPulse(), screenHeight, space, null, "bottom_left");
                controls.highlight("preview0");
                statusBar.render(group, scene, null, new ChipPulse(), screenHeight, space, null, "top_left");
            };
            postDelayed(shiftFocus, 1000);
            postDelayed(dimLights, 2000);
        }
    }

    private ChipBar addSample(Settings scene, ChipLayout.Group group, String position, int width, int gravity, int inset) {
        ChipBar bar = new ChipBar(getContext());
        bar.render(group, scene, null, new ChipPulse(), screenHeight, width, null, position);
        LayoutParams lp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, gravity);
        lp.setMargins(inset, inset * 2, inset, inset * 2);
        stage.addView(bar, lp);
        return bar;
    }

    boolean moveSample(int key, Look look) {
        if (controls == null) return false;
        boolean panel = samples.containsKey("bottom_left");
        List<Map<String, Object>> rows = samples.get(panel ? "bottom_left" : "top_left").all;
        selected = ChipLayout.moveWithNav(samples, rows, selected, key, panel ? "look" : "row", look.style);
        controls.highlight((String) rows.get(selected).get("id"));
        return true;
    }

    private void place(View child, int x, int y, int width, int height) {
        LayoutParams params = new LayoutParams(width, height, Gravity.TOP | Gravity.LEFT);
        params.leftMargin = x;
        params.topMargin = y;
        stage.addView(child, params);
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        int height = thumbnail ? Math.round((float) width * screenHeight / screenWidth) : MeasureSpec.getSize(heightSpec);
        stage.measure(MeasureSpec.makeMeasureSpec(screenWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(screenHeight, MeasureSpec.EXACTLY));
        stage.setScaleX((float)width / screenWidth);
        stage.setScaleY((float)height / screenHeight);
        setMeasuredDimension(width, height);
    }
}
