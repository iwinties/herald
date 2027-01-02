package co.tbrkr.herald;

import android.app.Activity;
import android.app.Dialog;
import android.content.ComponentName;
import android.content.Intent;
import android.widget.FrameLayout;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.PowerManager;
import android.os.SystemClock;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Space;
import android.widget.TextView;
import android.widget.Toast;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/** Local, D-pad-operated controls. The service owns all settings and pairing state. */
public final class SettingsActivity extends Activity {
    private static final int TEXT = 0xffe8ecf2, MUTED = 0xff93a0b4, SUBTLE = 0xff6e7e94, BLUE = 0xff3ba3e0;
    private static final int GOLD_LIGHT = 0xfff7d972, GOLD_MID = 0xffe5b83b, GOLD_DARK = 0xffc68616;
    private static final int GOLD_STROKE = 0xffffeba8, GOLD_INK = 0xff1b1203, GOLD_TEXT = 0xfff5d46e;
    private static final int GREEN = 0xff66bb6a, GREEN_BG = 0x2666bb6a;
    private static final int AMBER = 0xffffb74d, AMBER_BG = 0x26ffb74d;
    private static final int HEART = 0xffff4d5e, HEART_TEXT = 0xffffa9b1;
    private static final int RED = 0xffe57373, RED_BG = 0x24e57373;
    private static final String COLORS = "#4FC3F7 #FFB74D #81C784 #E57373 #BA68C8 #FFF176 #90A4AE #B0BEC5 #4DB6AC #F06292 #000000 #FFFFFF";
    private final Handler main = new Handler(android.os.Looper.getMainLooper());
    private final List<View> tabs = new ArrayList<>();
    private final List<View> tabIndicators = new ArrayList<>();
    private final List<TextView> tabLabels = new ArrayList<>();
    private ScrollView contentScroll;
    private LinearLayout rows;
    private LinearLayout footerBar;
    private View brandProBadge;
    private View proTabBadge, proTabActiveDot;
    private TextView ntfyStatus;
    private TextView pairingStatus, pairingFingerprint, ancsNote;
    private long nextAncs;
    private static final int ANCS_PERMISSIONS = 1;
    private final List<TextView> statusViews = new ArrayList<>();
    private TextView shortcutStatus;
    private boolean shownPause;
    private long nextShortcutStatus;
    private int statusStart;
    private long nextStatus;
    private boolean started;
    private boolean receiving;
    private String receivingStatus;
    private TestCard testCard;
    private Dialog keyTest;
    private FrameLayout liveLookOverlay;
    private View previewTile;
    private final Runnable endPreview = this::dismissLookPreview;
    private HeraldService service;
    private boolean resumedOnOpen;
    private int shownConflict;
    /** Replacement port offered with the conflict; it changes when the suggestion is taken meanwhile. */
    private int shownSuggestion;
    private int section;
    private boolean rendering;
    private Runnable pendingSection;
    private Runnable pendingLookBatch;
    private int lookGridGen;
    private Object pendingRowFocusTag;
    private static final int LOOK_GRID_BATCH = 6;
    private String category, lastPairing;
    private String editingLook, integration;
    private boolean pickingLook;
    private Auth.Client selectedClient;
    private String proCode, proPollToken, proUrl, proError, proPrice;
    private boolean proBusy;
    private int proSessionGen, proConsecutiveErrors;
    private long proDeadlineElapsedMs, proMaxDeadlineElapsedMs;
    private Entitlements fallbackEntitlements;
    private FreePolicy settingsPolicy = FreePolicy.CURRENT;
    private PlayStore playStore;
    private String playPrice;
    private String supporterPrice;
    /** The code on the page was requested for Supporter Edition. */
    private boolean proSupporter;
    private boolean playLoaded;
    private String playStatus;
    private boolean playUnavailable;
    private boolean playActivating;
    private boolean playRestoreRequested;

    private ShowcasePolicy.Launch settingsLaunch;
    private boolean ownershipChecked;
    private FrameLayout demoPanel;
    private Dialog previewDialog;
    private MenuSample menuSample;
    private View demoFocus, settingsFrame;
    private HeraldService demoOwner;
    private final Runnable endDemo = this::closeDemo;

    private void beginSettingsLaunch(Bundle state) {
        Intent intent = getIntent();
        boolean direct = intent != null && SettingsModel.explicitLaunch(state == null,
                Intent.ACTION_MAIN.equals(intent.getAction()),
                intent.hasCategory(Intent.CATEGORY_LEANBACK_LAUNCHER) || intent.hasCategory(Intent.CATEGORY_LAUNCHER),
                intent.getData() != null || intent.getSelector() != null ||
                (intent.getFlags() & (Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY | Intent.FLAG_ACTIVITY_BROUGHT_TO_FRONT)) != 0);
        settingsLaunch = new ShowcasePolicy.Launch(direct && HeraldService.instance() != null,
                SystemClock.elapsedRealtime(), Entitlements.isPlayBuild());
    }

    @Override public void onUserInteraction() {
        super.onUserInteraction();
        settingsLaunch.cancel();
    }

    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (!focus) {
            settingsLaunch.cancel();
            // A voluntary preview is a dialog with its own focused window.
            if (demoPanel != null) closeDemo();
        } else considerDemo();
    }

    @Override protected void onPause() {
        settingsLaunch.cancel();
        closeDemo();
        super.onPause();
    }

    private boolean clearForDemo() {
        return started && receiving && !isFinishing() && hasWindowFocus() && section == 0
                && service != null && service == HeraldService.instance() && !resumedOnOpen
                && !HeraldService.startPending && !HeraldService.startRefused && !settingsPolicy.repair
                && !getSharedPreferences("herald", MODE_PRIVATE).getBoolean("start_error", false)
                && proCode == null && !proBusy && !playActivating && !playRestoreRequested && !playUnavailable
                && playStatus == null && (!Entitlements.isPlayBuild() || ownershipChecked)
                && service.clearForShowcase();
    }

    private void considerDemo() {
        if (!hasWindowFocus() || demoPanel != null) return;
        // Resolve ownership during the initial window opening only. A store callback after that
        // (ShowcasePolicy.Launch names the limit), user input, a cancellation or a return from
        // another screen never schedules a prompt.
        settingsLaunch.at(SystemClock.elapsedRealtime());
        if (Entitlements.isPlayBuild() && !ownershipChecked) return;
        int index = settingsLaunch.take(service == null ? null : service.showcase,
                System.currentTimeMillis() / 1000L, this::clearForDemo);
        if (index < 0) return;
        demoOwner = service;
        demoOwner.showcaseInterrupted = endDemo;
        if (!clearForDemo()) { closeDemo(); return; }
        demoFocus = getCurrentFocus();
        FrameLayout host = findViewById(android.R.id.content);
        FrameLayout panel = demoPanel = new FrameLayout(this);
        panel.setBackgroundColor(0xff0b1018);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(cardBox(0xff1b2a3b, 0xff0f1825, 0x665797ae, .025f));
        int pad = sh(.04f);
        card.setPadding(pad, pad, pad, pad);
        String[] scene = getResources().getStringArray(R.array.showcase_scenes);
        int offset = SettingsModel.sceneLine(index, 0);
        heading(card, "HERALD PRO   ·   " + (index + 1) + " / 3", .021f, GOLD_LIGHT, true);
        heading(card, scene[offset], .048f, TEXT, true).setPadding(0, sh(.012f), 0, 0);
        heading(card, scene[offset + 1], .026f, TEXT, false);
        // What Pro is, in the line the Pro page opens with. It names no price: the page behind the
        // activation code does, and Google Play shows its own.
        boolean play = Entitlements.isPlayBuild();
        heading(card, getString(play ? R.string.play_once : R.string.pro_home), .021f, MUTED, false)
                .setPadding(0, sh(.006f), 0, 0);
        TextView picture = heading(card, getString(R.string.tips_sample), .026f, 0xff9ee5ef, true);
        picture.setGravity(Gravity.CENTER);
        picture.setBackground(shape(0xff0b141e, false));
        LinearLayout.LayoutParams area = new LinearLayout.LayoutParams(-1, sh(.125f));
        area.topMargin = area.bottomMargin = sh(.018f);
        picture.setLayoutParams(area);
        if (settingsPolicy.existing) heading(card, getString(R.string.tips_kept), .021f, MUTED, false);
        Button keep = button(card, getString(R.string.tips_continue));
        keep.setOnClickListener(v -> closeDemo());
        button(card, getString(R.string.tips_try)).setOnClickListener(v -> {
            if (!clearForDemo()) { closeDemo(); return; }
            // Text frames only. No real HUD, audio, stream, notification or remote action.
            picture.animate().cancel();
            if (sceneStep != null) picture.removeCallbacks(sceneStep);
            sceneStep = new Runnable() {
                int step;
                public void run() {
                    if (demoPanel != panel) return;
                    if (!clearForDemo()) { closeDemo(); return; }
                    picture.setText(step < 3 ? scene[offset + 2 + step] : getString(R.string.tips_sample));
                    picture.setAlpha(.62f);
                    picture.animate().alpha(1f).setDuration(220).start();
                    if (++step <= 3) picture.postDelayed(this, step == 3 ? 3400 : 3300);
                }
            };
            sceneStep.run();
        });
        // The press asks for the activation code at once, so the button says so. The Google Play
        // edition has no code: it opens the Pro page on its purchase button.
        button(card, getString(play ? R.string.tips_unlock : R.string.activate_phone)).setOnClickListener(v -> {
            boolean ready = clearForDemo();
            closeDemo();
            if (!ready) return;
            openHeraldProSection(ProClient.SCREEN_REMINDER);
            View buy = play ? rows.findViewWithTag(BUY_TAG) : null;
            if (buy != null) buy.requestFocus();
        });
        button(card, getString(R.string.restore)).setOnClickListener(v -> {
            boolean ready = clearForDemo();
            closeDemo();
            if (!ready) return;
            openHeraldProSection(ProClient.SCREEN_REMINDER);
            if (play) restorePlay();
        });
        button(card, getString(R.string.tips_never)).setOnClickListener(v -> {
            if (demoOwner != null && !demoOwner.showcase.setReminders(false)) feedback(getString(R.string.tips_failed));
            closeDemo();
        });
        panel.addView(card, new FrameLayout.LayoutParams(Math.min(sh(1.14f),
                (int)(getResources().getDisplayMetrics().widthPixels * .92f)), -2, Gravity.CENTER));
        if (!clearForDemo()) { closeDemo(); return; }
        settingsFrame.setVisibility(View.INVISIBLE);
        host.addView(panel);
        keep.requestFocus();
    }

    private Runnable sceneStep;

    /** Only promotional dialogs yield to a real event. Leave editors, drafts and checkout alone. */
    private void watchPreview(Dialog dialog) {
        settingsLaunch.cancel();
        if (previewDialog != null) closeDemo();
        previewDialog = dialog;
        dialog.setOnDismissListener(ignored -> {
            // Dismiss callbacks can arrive after switching from the gallery to the sample room.
            if (previewDialog == dialog) closeDemo();
        });
        demoOwner = HeraldService.instance();
        if (demoOwner != null) {
            demoOwner.showcaseInterrupted = endDemo;
            if (demoOwner.previewInterrupted()) closeDemo();
        }
    }

    private boolean currentPreview(Dialog dialog) {
        return dialog != null && dialog == previewDialog && dialog.isShowing()
                && demoOwner == HeraldService.instance() && (demoOwner == null || !demoOwner.previewInterrupted());
    }

    private void closeDemo() {
        if (demoOwner != null && demoOwner.showcaseInterrupted == endDemo) demoOwner.showcaseInterrupted = null;
        demoOwner = null;
        if (menuSample != null) {
            menuSample.reset();
            menuSample = null;
        }
        Dialog dialog = previewDialog;
        previewDialog = null;
        if (dialog != null && dialog.isShowing()) dialog.dismiss();
        if (demoPanel == null) return;
        if (demoPanel.getParent() != null) ((FrameLayout)demoPanel.getParent()).removeView(demoPanel);
        demoPanel = null;
        sceneStep = null;
        settingsFrame.setVisibility(View.VISIBLE);
        if (demoFocus == null || !demoFocus.requestFocus()) tabs.get(section).requestFocus();
        demoFocus = null;
    }

    private void restorePlay() {
        playRestoreRequested = true;
        playStatus = getString(R.string.play_check);
        render(0);
        if (playStore == null) startPlayStore();
        else playStore.queryOwned();
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        // The edition decides how long the launch may wait, so read it first.
        Entitlements.setPlayBuild(HeraldService.readPlayBuildFlag(this));
        beginSettingsLaunch(state);
        try { settingsPolicy = HeraldService.readPolicy(this); }
        catch (java.io.IOException unavailable) { /* Setup offers a retry. */ }
        receiving = HeraldService.receiving(this);
        section = state == null ? 0 : Math.max(0, SettingsModel.SECTIONS.indexOf(state.getString("sectionName")));
        if (state != null && SettingsModel.INTEGRATIONS.contains(state.getString("integration")))
            integration = state.getString("integration");
        if (state != null) {
            long savedDeadline = state.getLong("proDeadlineElapsedMs", 0L);
            String savedCode = state.getString("proCode");
            String savedTok = state.getString("proPollToken");
            String savedUrl = state.getString("proUrl");
            if (savedCode != null && savedTok != null && savedUrl != null && savedDeadline > SystemClock.elapsedRealtime()) {
                proCode = savedCode;
                proPollToken = savedTok;
                proUrl = savedUrl;
                proPrice = state.getString("proPrice");
                supporterPrice = state.getString("supporterPrice");
                proSupporter = state.getBoolean("proSupporter");
                proDeadlineElapsedMs = savedDeadline;
                proMaxDeadlineElapsedMs = state.getLong("proMaxDeadlineElapsedMs", savedDeadline);
            }
        }
        LinearLayout frame = new LinearLayout(this);
        frame.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xff10151e, 0xff090d13}));
        frame.setOrientation(LinearLayout.HORIZONTAL);
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        frame.setOnApplyWindowInsetsListener((view, insets) -> {
            String window;
            int left, top, right, bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
                left = bars.left; top = bars.top; right = bars.right; bottom = bars.bottom;
                window = getWindowManager().getCurrentWindowMetrics().getBounds().flattenToString();
            } else {
                left = insets.getSystemWindowInsetLeft(); top = insets.getSystemWindowInsetTop();
                right = insets.getSystemWindowInsetRight(); bottom = insets.getSystemWindowInsetBottom();
                window = getWindow().getDecorView().getWidth() + "x" + getWindow().getDecorView().getHeight();
            }
            view.setPadding(left, top, right, bottom);
            // The emulator check (plan.md E05) compares the content bounds against these.
            android.util.Log.i(HeraldService.TAG, "settings window " + window + " insets "
                    + left + "," + top + "," + right + "," + bottom);
            return insets;
        });
        LinearLayout sections = railColumn(frame);
        View railDivider = new View(this);
        railDivider.setBackgroundColor(0xff1f2a38);
        frame.addView(railDivider, new LinearLayout.LayoutParams(Math.max(1, sh(.0015f)), -1));

        LinearLayout rightPane = new LinearLayout(this);
        rightPane.setOrientation(LinearLayout.VERTICAL);
        frame.addView(rightPane, new LinearLayout.LayoutParams(0, -1, 75));
        contentScroll = new ScrollView(this);
        contentScroll.setId(R.id.herald_content);
        contentScroll.setFocusable(false);
        contentScroll.setFillViewport(true);
        rightPane.addView(contentScroll, new LinearLayout.LayoutParams(-1, 0, 1f));
        rows = new LinearLayout(this);
        rows.setPadding(sh(.038f), sh(.034f), sh(.038f), sh(.028f));
        rows.setClipToPadding(false);
        rows.setClipChildren(false);
        rows.setOrientation(LinearLayout.VERTICAL);
        contentScroll.addView(rows);

        View footerLine = new View(this);
        footerLine.setBackgroundColor(0x1effffff);
        rightPane.addView(footerLine, new LinearLayout.LayoutParams(-1, Math.max(1, sh(.0012f))));
        footerBar = new LinearLayout(this);
        footerBar.setOrientation(LinearLayout.HORIZONTAL);
        footerBar.setGravity(Gravity.CENTER_VERTICAL);
        footerBar.setBackgroundColor(0x990c1118);
        footerBar.setPadding(sh(.038f), sh(.011f), sh(.038f), sh(.011f));
        footerBar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        rightPane.addView(footerBar, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout brand = new LinearLayout(this);
        brand.setGravity(Gravity.CENTER_VERTICAL);
        sections.addView(brand);
        android.widget.ImageView mark = new android.widget.ImageView(this);
        mark.setImageResource(R.drawable.herald_mark);
        mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        brand.addView(mark, new LinearLayout.LayoutParams(sh(.066f), sh(.066f)));
        heading(brand, " Herald", .036f, TEXT, true);
        brandProBadge = proBadge(true);
        LinearLayout.LayoutParams bplp = new LinearLayout.LayoutParams(-2, -2);
        bplp.leftMargin = sh(.010f);
        brand.addView(brandProBadge, bplp);
        brand.setPadding(sh(.006f), 0, 0, sh(.026f));

        for (int i = 0; i < SettingsModel.SECTIONS.size(); i++) {
            final int index = i;
            final String tabName = SettingsModel.SECTIONS.get(i);
            final boolean isProTab = "Herald Pro".equals(tabName);
            if ("Status".equals(tabName)) {
                View sep = new View(this);
                sep.setBackgroundColor(0x22ffffff);
                LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-1, Math.max(1, sh(.0012f)));
                slp.topMargin = sh(.012f);
                slp.bottomMargin = sh(.010f);
                sections.addView(sep, slp);
            }
            LinearLayout tab = new LinearLayout(this) {
                @Override public CharSequence getAccessibilityClassName() { return Button.class.getName(); }
            };
            tab.setOrientation(LinearLayout.HORIZONTAL);
            tab.setGravity(Gravity.CENTER_VERTICAL);
            tab.setFocusable(true);
            tab.setContentDescription(sectionTitle(tabName));
            StateListDrawable background = new StateListDrawable();
            if (isProTab) {
                background.addState(new int[]{android.R.attr.state_focused}, shapeStroke(0xff382c12, GOLD_MID));
                background.addState(new int[]{android.R.attr.state_selected}, shape(0xff2a2518, false));
            } else {
                background.addState(new int[]{android.R.attr.state_focused}, shape(0xff21435e, true));
                background.addState(new int[]{android.R.attr.state_selected}, shape(0xff223242, false));
            }
            background.addState(new int[0], shape(Color.TRANSPARENT, false));
            tab.setBackground(background);
            tab.setPadding(sh(.008f), 0, sh(.014f), 0);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(-1, sh(.053f));
            tlp.topMargin = sh(.004f);
            sections.addView(tab, tlp);

            View indicator = new View(this);
            GradientDrawable indDraw = new GradientDrawable();
            indDraw.setCornerRadius(sh(.004f));
            indDraw.setColor(isProTab ? GOLD_MID : BLUE);
            indicator.setBackground(indDraw);
            indicator.setVisibility(View.INVISIBLE);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(Math.max(3, sh(.004f)), sh(.026f));
            ilp.rightMargin = sh(.012f);
            tab.addView(indicator, ilp);
            tabIndicators.add(indicator);

            View iconView = IconViews.make(this, SettingsModel.sectionIcon(tabName), sh(.023f),
                    isProTab ? GOLD_TEXT : MUTED, null);
            if (iconView != null) {
                iconView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                LinearLayout.LayoutParams iclp = new LinearLayout.LayoutParams(sh(.028f), sh(.028f));
                iclp.rightMargin = sh(.012f);
                tab.addView(iconView, iclp);
            }

            TextView labelView = new TextView(this);
            styleText(labelView);
            labelView.setText(sectionTitle(tabName));
            labelView.setTextColor(isProTab ? GOLD_TEXT : TEXT);
            labelView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            tab.addView(labelView, new LinearLayout.LayoutParams(0, -2, 1f));
            tabLabels.add(labelView);

            if (isProTab) {
                proTabBadge = proBadge(true);
                tab.addView(proTabBadge, new LinearLayout.LayoutParams(-2, -2));
                proTabActiveDot = statusPill(getString(R.string.active), GREEN, GREEN_BG, 0x6666bb6a);
                tab.addView(proTabActiveDot, new LinearLayout.LayoutParams(-2, -2));
            }

            tab.setFocusedByDefault(i == section);
            tabs.add(tab);
            tab.setOnFocusChangeListener((v, focus) -> {
                scale(v, focus);
                if (!focus || rendering) return;
                pendingRowFocusTag = null;
                cancelPendingSection();
                if (section != index) {
                    pendingSection = () -> {
                        pendingSection = null;
                        if (started && !isFinishing() && tabs.get(index).hasFocus() && section != index)
                            openSection(index, -1);
                    };
                    main.postDelayed(pendingSection, 110);
                }
            });
            tab.setOnClickListener(v -> openSection(index, 0));
            tab.setOnKeyListener((v, key, event) -> {
                if (key != KeyEvent.KEYCODE_DPAD_RIGHT) return false;
                if (event.getAction() == KeyEvent.ACTION_DOWN) openSection(index, 0);
                return true;
            });
        }
        rendering = true;
        settingsFrame = frame;
        setContentView(frame);
        refreshChrome();
        tabs.get(section).requestFocus();
        rendering = false;
        if (Build.VERSION.SDK_INT >= 33) getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::back);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString("sectionName", SettingsModel.SECTIONS.get(section));
        state.putString("integration", integration);
        if (proCode != null && proPollToken != null && proUrl != null && proDeadlineElapsedMs > SystemClock.elapsedRealtime()) {
            state.putString("proCode", proCode);
            state.putString("proPollToken", proPollToken);
            state.putString("proUrl", proUrl);
            state.putString("proPrice", proPrice);
            state.putString("supporterPrice", supporterPrice);
            state.putBoolean("proSupporter", proSupporter);
            state.putLong("proDeadlineElapsedMs", proDeadlineElapsedMs);
            state.putLong("proMaxDeadlineElapsedMs", proMaxDeadlineElapsedMs);
        }
    }

    @Override public void onStart() {
        super.onStart();
        started = true;
        if (HeraldService.instance() == null && !HeraldService.startPending && HeraldService.receiving(this)
                && !getSharedPreferences("herald", MODE_PRIVATE).getBoolean("start_error", false))
            resumedOnOpen = HeraldService.tryStart(this, "open");
        poll.run();
        if (proCode != null && proPollToken != null && !activeEntitlements().isPro()) {
            if (proDeadlineElapsedMs > 0L && SystemClock.elapsedRealtime() < proDeadlineElapsedMs) {
                proSessionGen++;
                scheduleProPoll(proSessionGen, proCode, proPollToken, 1000L);
            } else {
                stopProPoll();
            }
        }
    }

    @Override public void onResume() {
        super.onResume();
        fallbackEntitlements = null;
        ownershipChecked = false;
        if (Entitlements.isPlayBuild()) {
            if (playStore == null) {
                startPlayStore();
            } else if (!playUnavailable && !playActivating && !activeEntitlements().isPro() && !activeEntitlements().isDeactivated()) {
                playStore.queryOwned();
            }
        }
        render(rows.indexOfChild(rows.getFocusedChild()));
    }

    @Override protected void onDestroy() {
        if (playStore != null) {
            playStore.stop();
            playStore = null;
        }
        super.onDestroy();
    }

    private boolean isHeraldProSection() {
        return "Herald Pro".equals(SettingsModel.SECTIONS.get(section));
    }

    private void startPlayStore() {
        PlayStore loaded = PlayStore.load();
        if (loaded == null) return;
        playStore = loaded;
        playUnavailable = false;
        loaded.start(this, new PlayStore.Listener() {
            @Override public void onReady(String proPrice, String supporter) {
                if (playStore != loaded) return;
                playUnavailable = false;
                playLoaded = true;
                playPrice = proPrice;
                supporterPrice = supporter;
                if (isHeraldProSection()) render(rows.indexOfChild(rows.getFocusedChild()));
            }

            @Override public void onUnavailable(int responseCode) {
                if (playStore != loaded) return;
                settingsLaunch.cancel();
                closeDemo();
                playUnavailable = true;
                playPrice = null;
                supporterPrice = null;
                playRestoreRequested = false;
                if (isHeraldProSection()) render(rows.indexOfChild(rows.getFocusedChild()));
            }

            @Override public void onOwned(List<PlayStore.Owned> owned, boolean fromPurchaseFlow) {
                if (playStore != loaded) return;
                ownershipChecked = owned != null && owned.isEmpty() && !fromPurchaseFlow && !playRestoreRequested;
                if (ownershipChecked) considerDemo();
                else { settingsLaunch.cancel(); closeDemo(); }
                boolean restore = playRestoreRequested;
                playRestoreRequested = false;
                // onResume after the purchase sheet can report the same purchase again.
                if (playActivating && !restore) return;
                if (owned == null || owned.isEmpty()) {
                    if (restore) {
                        playStatus = fromPurchaseFlow ? null : "No Herald Pro purchase found for this Google account.";
                        if (isHeraldProSection()) render(rows.indexOfChild(rows.getFocusedChild()));
                    }
                    return;
                }
                Entitlements ent = activeEntitlements();
                if (!fromPurchaseFlow && !restore && (ent.isPro() || ent.isDeactivated())) {
                    return;
                }
                PlayStore.Owned target = PlayActivation.pick(owned);
                if (target != null && !target.pending) {
                    playStatus = getString(R.string.pro_activating);
                    if (isHeraldProSection()) render(rows.indexOfChild(rows.getFocusedChild()));
                    playActivating = true;
                    PlayActivation.handle(SettingsActivity.this, ent, loaded, target, outcome -> {
                        playActivating = false;
                        if (playStore != loaded) return;
                        playStatus = outcome == PlayVerify.Outcome.ACTIVATED ? null : PlayVerify.message(outcome);
                        if (outcome == PlayVerify.Outcome.ACTIVATED) {
                            feedback(getString(R.string.pro_active));
                        }
                        if (isHeraldProSection()) render(0);
                    });
                } else if (target != null) {
                    playStatus = PlayVerify.message(PlayVerify.Outcome.PENDING);
                    if (isHeraldProSection()) render(rows.indexOfChild(rows.getFocusedChild()));
                }
            }

            @Override public void onCanceled() {
                if (playStore != loaded) return;
                settingsLaunch.cancel();
                closeDemo();
                playRestoreRequested = false;
                playStatus = null;
                if (isHeraldProSection()) render(rows.indexOfChild(rows.getFocusedChild()));
            }

            @Override public void onError(int responseCode) {
                if (playStore != loaded) return;
                settingsLaunch.cancel();
                closeDemo();
                playRestoreRequested = false;
                playStatus = getString(R.string.play_error, responseCode);
                if (isHeraldProSection()) render(rows.indexOfChild(rows.getFocusedChild()));
            }
        });
    }

    @Override public void onStop() {
        started = false;
        resumedOnOpen = false;
        dismissLookPreview();
        if (testCard != null) testCard.dismiss();
        if (keyTest != null) keyTest.dismiss();
        if (pairingStatus != null) pairingStatus.setText("");
        // Suspend polling without discarding an active QR session so returning from background resumes seamlessly.
        // If no code was issued yet, clear the busy flag so returning does not strand the waiting screen.
        proSessionGen++;
        if (proCode == null) proBusy = false;
        secureCode(false);
        cancelPendingSection();
        cancelPendingLooks();
        main.removeCallbacks(poll);
        super.onStop();
    }

    private Boolean setupListenerConnected;
    private final Runnable poll = new Runnable() {
        public void run() {
            if (demoPanel != null && !clearForDemo()) closeDemo();
            HeraldService current = HeraldService.instance();
            if (previewDialog != null && !currentPreview(previewDialog)) closeDemo();
            if (menuSample != null && !menuSample.ready()) closeDemo();
            boolean on = HeraldService.receiving(SettingsActivity.this);
            boolean error = HeraldService.startRefused || getSharedPreferences("herald", MODE_PRIVATE).getBoolean("start_error", false);
            String status = Setup.receivingStatus(on, HeraldService.startPending, error);
            int conflict = current == null ? 0 : current.portConflict();
            int suggestion = current == null || conflict == 0 ? 0 : current.suggestedPort();
            if (current != service || on != receiving || !status.equals(receivingStatus) || conflict != shownConflict
                    || suggestion != shownSuggestion
                    || (setupListenerConnected != null && setupListenerConnected != TvStateNotificationListener.isConnected())) {
                int focused = rows.indexOfChild(rows.getFocusedChild());
                receiving = on;
                receivingStatus = status;
                shownConflict = conflict;
                shownSuggestion = suggestion;
                service = current;
                if (service != null) fallbackEntitlements = null;
                render(focused);
            }
            if ((proCode != null || proBusy) && activeEntitlements().isPro()) {
                stopProPoll();
                feedback(getString(R.string.pro_active));
                render(0);
            }
            if (service != null && pairingStatus != null) {
                String paired = service.auth().pairedName();
                if (!java.util.Objects.equals(paired, lastPairing)) render(rows.hasFocus() ? 1 : -1);
                else updatePairing();
            }
            if (service != null && ancsNote != null && android.os.SystemClock.uptimeMillis() >= nextAncs) updateAncs();
            if (service != null && ntfyStatus != null) ntfyStatus.setText("Status    " + service.ntfyStatus());
            if (!statusViews.isEmpty() && android.os.SystemClock.uptimeMillis() >= nextStatus) refreshStatus();
            if (shortcutStatus != null && android.os.SystemClock.uptimeMillis() >= nextShortcutStatus) {
                if (shownPause != RemoteShortcutHost.paused(SettingsActivity.this)) rerender();
                else updateShortcutStatus();
            }
            main.postDelayed(this, 250);
        }
    };

    @Override public void onBackPressed() { back(); }
    private void back() {
        if (demoPanel != null) { closeDemo(); return; }
        if (liveLookOverlay != null) { dismissLookPreview(); return; }
        if (testCard != null && testCard.dismiss()) return;
        if (pickingLook) {
            pickingLook = false;
            render(0);
        } else if (editingLook != null) {
            String id = editingLook;
            editingLook = null;
            render(0);
            View tile = rows.findViewWithTag(id);
            if (tile != null) tile.requestFocus();
            else pendingRowFocusTag = id;
        } else if (category != null || selectedClient != null) {
            String previous = category == null ? selectedClient.name : category;
            category = null;
            selectedClient = null;
            render(0);
            View row = rows.findViewWithTag(previous);
            if (row != null) row.requestFocus();
        } else if (integration != null) {
            String previous = integration;
            integration = null;
            render(0);
            View link = rows.findViewWithTag(previous);
            if (link != null) link.requestFocus();
        } else if (proCode != null || proBusy) {
            stopProPoll();
            render(0);
        } else if (rows.hasFocus()) {
            pendingRowFocusTag = null;
            tabs.get(section).requestFocus();
        } else finish();
    }

    private int sh(float fraction) {
        return Math.round(getResources().getDisplayMetrics().heightPixels * fraction);
    }
    private LinearLayout railColumn(LinearLayout frame) {
        ScrollView scroll = new ScrollView(this);
        scroll.setId(R.id.herald_rail);
        scroll.setFocusable(false);
        scroll.setBackgroundColor(0xff141c26);
        frame.addView(scroll, new LinearLayout.LayoutParams(0, -1, 25));
        LinearLayout column = new LinearLayout(this);
        column.setPadding(sh(.022f), sh(.034f), sh(.020f), sh(.028f));
        column.setClipToPadding(false);
        // Let focus outlines draw into the column padding.
        column.setClipChildren(false);
        column.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(column);
        return column;
    }
    private GradientDrawable shape(int fill, boolean stroke) {
        return shapeStroke(fill, stroke ? BLUE : 0);
    }
    private GradientDrawable shapeStroke(int fill, int strokeColor) {
        GradientDrawable draw = new GradientDrawable();
        draw.setColor(fill);
        draw.setCornerRadius(sh(.012f));
        if (strokeColor != 0) draw.setStroke(Math.max(2, sh(.0022f)), strokeColor);
        return draw;
    }
    private GradientDrawable cardBox(int topColor, int bottomColor, int strokeColor, float radiusFraction) {
        GradientDrawable draw = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{topColor, bottomColor});
        draw.setCornerRadius(sh(radiusFraction));
        if (strokeColor != 0) draw.setStroke(Math.max(1, sh(.0016f)), strokeColor);
        return draw;
    }
    private TextView proBadge(boolean compact) {
        TextView badge = new TextView(this);
        badge.setText("PRO");
        badge.setTextColor(GOLD_INK);
        badge.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh(compact ? .0145f : .0175f));
        badge.setLetterSpacing(0.08f);
        badge.setIncludeFontPadding(false);
        badge.setSingleLine(true);
        badge.setGravity(Gravity.CENTER);
        int hPad = sh(compact ? .010f : .014f);
        int vPad = sh(compact ? .0035f : .005f);
        badge.setPadding(hPad, vPad, hPad, vPad);
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{GOLD_LIGHT, GOLD_MID, GOLD_DARK});
        bg.setCornerRadius(sh(.03f));
        bg.setStroke(Math.max(1, sh(.0014f)), GOLD_STROKE);
        badge.setBackground(bg);
        badge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return badge;
    }
    private TextView statusPill(String text, int fg, int bgColor, int strokeColor) {
        TextView pill = new TextView(this);
        pill.setText(text);
        pill.setTextColor(fg);
        pill.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        pill.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh(.0165f));
        pill.setIncludeFontPadding(false);
        pill.setSingleLine(true);
        pill.setGravity(Gravity.CENTER);
        pill.setPadding(sh(.012f), sh(.0045f), sh(.012f), sh(.0045f));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(sh(.03f));
        if (strokeColor != 0) bg.setStroke(Math.max(1, sh(.0012f)), strokeColor);
        pill.setBackground(bg);
        pill.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return pill;
    }
    private View toggleSwitch(boolean on) {
        int trackW = sh(.052f);
        int trackH = sh(.028f);
        int thumbD = sh(.020f);
        int pad = (trackH - thumbD) / 2;
        FrameLayout track = new FrameLayout(this);
        GradientDrawable trackBg = new GradientDrawable();
        trackBg.setCornerRadius(trackH / 2f);
        trackBg.setColor(on ? BLUE : 0xff2b3646);
        trackBg.setStroke(Math.max(1, sh(.0014f)), on ? 0xff7fd0fa : 0xff465468);
        track.setBackground(trackBg);
        View thumb = new View(this);
        GradientDrawable thumbBg = new GradientDrawable();
        thumbBg.setShape(GradientDrawable.OVAL);
        thumbBg.setColor(on ? 0xffffffff : 0xffadb9ca);
        thumb.setBackground(thumbBg);
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(thumbD, thumbD,
                (on ? Gravity.END : Gravity.START) | Gravity.CENTER_VERTICAL);
        tlp.leftMargin = pad;
        tlp.rightMargin = pad;
        track.addView(thumb, tlp);
        track.setLayoutParams(new LinearLayout.LayoutParams(trackW, trackH));
        track.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return track;
    }
    private void bindLeftToRail(View view) {
        view.setOnKeyListener((v, key, event) -> {
            if (key != KeyEvent.KEYCODE_DPAD_LEFT) return false;
            if (event.getAction() == KeyEvent.ACTION_DOWN) tabs.get(section).requestFocus();
            return true;
        });
    }
    private LinearLayout accentCtaButton(LinearLayout parent, String mdiIcon, String labelText, boolean gold, Runnable run) {
        LinearLayout btn = new LinearLayout(this) {
            @Override public CharSequence getAccessibilityClassName() { return Button.class.getName(); }
        };
        btn.setOrientation(LinearLayout.HORIZONTAL);
        btn.setGravity(Gravity.CENTER);
        btn.setFocusable(true);
        btn.setContentDescription(labelText);
        StateListDrawable states = new StateListDrawable();
        if (gold) {
            GradientDrawable focused = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                    new int[]{0xffffe38a, GOLD_LIGHT, GOLD_MID});
            focused.setCornerRadius(sh(.014f));
            focused.setStroke(Math.max(3, sh(.003f)), 0xffffffff);
            GradientDrawable normal = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                    new int[]{GOLD_LIGHT, GOLD_MID, GOLD_DARK});
            normal.setCornerRadius(sh(.014f));
            normal.setStroke(Math.max(1, sh(.0015f)), GOLD_STROKE);
            states.addState(new int[]{android.R.attr.state_focused}, focused);
            states.addState(new int[0], normal);
        } else {
            GradientDrawable focused = shapeStroke(0xff4db3eb, 0xffffffff);
            GradientDrawable normal = shapeStroke(0xff2b87bc, 0xff67c2f0);
            states.addState(new int[]{android.R.attr.state_focused}, focused);
            states.addState(new int[0], normal);
        }
        btn.setBackground(states);
        btn.setPadding(sh(.026f), sh(.013f), sh(.026f), sh(.013f));
        btn.setOnFocusChangeListener(this::scale);
        int ink = gold ? GOLD_INK : 0xffffffff;
        if (mdiIcon != null) {
            View ic = IconViews.make(this, mdiIcon, sh(.024f), ink, null);
            if (ic != null) {
                ic.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                LinearLayout.LayoutParams iclp = new LinearLayout.LayoutParams(sh(.028f), sh(.028f));
                iclp.rightMargin = sh(.010f);
                btn.addView(ic, iclp);
            }
        }
        TextView tv = new TextView(this);
        tv.setText(labelText);
        tv.setTextColor(ink);
        tv.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh(.0225f));
        tv.setSingleLine(true);
        tv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        btn.addView(tv);
        btn.setOnClickListener(v -> act(run));
        parent.addView(btn);
        return btn;
    }
    private void scale(View view, boolean focus) {
        float size = focus ? 1.012f : 1f;
        view.animate().scaleX(size).scaleY(size).setDuration(150).start();
    }
    private void styleText(TextView view) {
        view.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        view.setTextColor(TEXT);
        view.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh(.023f));
        view.setSingleLine(true);
        view.setEllipsize(android.text.TextUtils.TruncateAt.END);
    }

    private void styleRow(View view) {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused}, shape(0x2e3ba3e0, true));
        states.addState(new int[0], shapeStroke(0xff19212c, 0x12ffffff));
        view.setBackground(states);
        view.setStateListAnimator(null);
        view.setElevation(0);
        view.setPadding(sh(.02f), 0, sh(.02f), 0);
        view.setFocusable(true);
        view.setOnFocusChangeListener(this::scale);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, sh(.056f));
        params.topMargin = sh(.007f);
        view.setLayoutParams(params);
    }
    private TextView heading(LinearLayout parent, String text, float size, int color, boolean bold) {
        TextView label = new TextView(this);
        label.setText(text);
        label.setTextColor(color);
        label.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh(size));
        if (bold) label.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        parent.addView(label);
        return label;
    }
    private Button button(LinearLayout parent, String label) {
        Button b = new Button(this);
        styleText(b);
        styleRow(b);
        b.setText(label);
        b.setAllCaps(false);
        parent.addView(b);
        return b;
    }
    private TextView line(String text) {
        TextView label = new TextView(this);
        styleText(label);
        styleRow(label);
        label.setTextColor(MUTED);
        // Keep long read-only pages scrollable with the remote.
        StateListDrawable background = new StateListDrawable();
        background.addState(new int[]{android.R.attr.state_focused}, shape(0xff254863, true));
        background.addState(new int[0], shape(Color.TRANSPARENT, false));
        label.setBackground(background);
        label.setText(text);
        bindLeftToRail(label);
        rows.addView(label);
        return label;
    }
    private TextView note(String text) {
        TextView label = new TextView(this);
        label.setText(text);
        label.setTextColor(MUTED);
        label.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh(.0215f));
        label.setLineSpacing(0f, 1.25f);
        label.setPadding(sh(.004f), sh(.006f), sh(.004f), sh(.010f));
        rows.addView(label, new LinearLayout.LayoutParams(-1, -2));
        return label;
    }
    private void feedback(String text) { Toast.makeText(this, text, Toast.LENGTH_LONG).show(); }

    private LinearLayout dialogCard(String title, boolean goldHeader, View bodyView) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(cardBox(0xff182230, 0xff111722, goldHeader ? 0xaaE5B83B : 0xff2f4259, .020f));
        int pad = sh(.032f);
        card.setPadding(pad, sh(.028f), pad, sh(.026f));

        if (title != null) {
            LinearLayout header = new LinearLayout(this);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            if (goldHeader) {
                View crown = IconViews.make(this, "mdi:crown", sh(.030f), GOLD_LIGHT, null);
                if (crown != null) {
                    LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(sh(.034f), sh(.034f));
                    clp.rightMargin = sh(.010f);
                    header.addView(crown, clp);
                }
            }
            heading(header, title, .031f, TEXT, true);
            if (goldHeader) {
                TextView pb = proBadge(false);
                LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-2, -2);
                plp.leftMargin = sh(.012f);
                header.addView(pb, plp);
            }
            header.setPadding(0, 0, 0, sh(.016f));
            card.addView(header, new LinearLayout.LayoutParams(-1, -2));
        }

        if (bodyView != null) {
            android.view.ViewGroup.LayoutParams existingLp = bodyView.getLayoutParams();
            int bodyH = existingLp != null && existingLp.height > 0 ? existingLp.height : -2;
            card.addView(bodyView, new LinearLayout.LayoutParams(-1, bodyH));
        }
        return card;
    }

    private LinearLayout dialogButtonRow(LinearLayout card) {
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
        rlp.topMargin = sh(.024f);
        card.addView(btnRow, rlp);
        return btnRow;
    }

    private Button dialogSecondaryButton(LinearLayout btnRow, String label, int rightMargin, Runnable onClick) {
        Button btn = new Button(this);
        styleText(btn);
        btn.setAllCaps(false);
        btn.setGravity(Gravity.CENTER);
        btn.setText(label);
        btn.setTextColor(TEXT);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused}, shape(0xff274560, true));
        states.addState(new int[0], shapeStroke(0xff1c2532, 0x44ffffff));
        btn.setBackground(states);
        btn.setStateListAnimator(null);
        btn.setPadding(sh(.024f), 0, sh(.024f), 0);
        btn.setFocusable(true);
        btn.setOnFocusChangeListener(this::scale);
        btn.setOnClickListener(v -> onClick.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, sh(.054f));
        lp.rightMargin = rightMargin;
        btnRow.addView(btn, lp);
        return btn;
    }

    private static void setCtaLabel(LinearLayout btn, String label) {
        btn.setContentDescription(label);
        for (int i = btn.getChildCount() - 1; i >= 0; i--) {
            View child = btn.getChildAt(i);
            if (child instanceof TextView) {
                ((TextView) child).setText(label);
                return;
            }
        }
    }

    private Dialog createFramelessDialog(View card) {
        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(card);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            dialog.getWindow().setDimAmount(0.74f);
        }
        return dialog;
    }

    private void presentFramelessDialog(Dialog dialog, int width, View toFocus) {
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT);
        }
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            dialog.getWindow().setDimAmount(0.74f);
            dialog.getWindow().setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT);
        }
        if (toFocus != null) toFocus.requestFocus();
    }

    private Dialog showStyledDialog(String title, boolean goldHeader, View bodyView,
                                    String negLabel, String posLabel, boolean posGold,
                                    boolean focusPos, Runnable onPos) {
        LinearLayout card = dialogCard(title, goldHeader, bodyView);

        final Dialog[] holder = new Dialog[1];
        View primaryBtn = null, secondaryBtn = null;
        if (negLabel != null || posLabel != null) {
            LinearLayout btnRow = dialogButtonRow(card);
            if (negLabel != null) {
                secondaryBtn = dialogSecondaryButton(btnRow, negLabel, posLabel != null ? sh(.014f) : 0,
                        () -> { if (holder[0] != null) holder[0].dismiss(); });
            }
            if (posLabel != null) {
                LinearLayout pos = accentCtaButton(btnRow, posGold ? "mdi:qrcode-scan" : null, posLabel, posGold, () -> {
                    if (holder[0] == null || !holder[0].isShowing()) return;
                    if (previewDialog == holder[0] && !currentPreview(holder[0])) { closeDemo(); return; }
                    holder[0].dismiss();
                    if (onPos != null) onPos.run();
                });
                pos.setLayoutParams(new LinearLayout.LayoutParams(-2, sh(.054f)));
                primaryBtn = pos;
            }
        }

        Dialog dialog = createFramelessDialog(card);
        holder[0] = dialog;
        int width = Math.round(getResources().getDisplayMetrics().widthPixels * .46f);
        View toFocus = focusPos ? (primaryBtn != null ? primaryBtn : secondaryBtn)
                : (secondaryBtn != null ? secondaryBtn : primaryBtn);
        presentFramelessDialog(dialog, width, toFocus);
        return dialog;
    }

    /** Inline examples stay inside their menu. No receiver operation, saved draft or reminder is involved. */
    private final class MenuSample implements Runnable {
        final Dialog dialog;
        final HeraldService owner;
        final LinearLayout options;
        final TextView caption;
        final String[] scenes = getResources().getStringArray(R.array.showcase_scenes);
        boolean home;
        int index;
        long start;

        MenuSample(Dialog dialog, HeraldService owner, LinearLayout body, int... choices) {
            this.dialog = dialog;
            this.owner = owner;
            options = new LinearLayout(SettingsActivity.this);
            options.setOrientation(LinearLayout.VERTICAL);
            body.addView(options, 1, new LinearLayout.LayoutParams(-1, -2));
            for (int scene : choices) {
                String title = scenes[SettingsModel.sceneLine(scene, 0)];
                Button b = button(options, getString(R.string.tips_try) + "  ·  " + title + "  ·  Pro  10 s");
                b.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh(.021f));
                b.setOnClickListener(v -> {
                    if (!ready()) return;
                    closeDemo();
                    menuSample = this;
                    demoOwner = owner;
                    owner.showcaseInterrupted = endDemo;
                    index = scene;
                    start = SystemClock.elapsedRealtime();
                    run();
                });
            }
            caption = heading(options, getString(R.string.tips_sample), .020f, 0xff9ee5ef, true);
            caption.setGravity(Gravity.CENTER);
            caption.setBackground(shape(0xff0b141e, false));
            caption.setLayoutParams(new LinearLayout.LayoutParams(-1, sh(.066f)));
            options.setVisibility(View.GONE);
        }

        boolean ready() {
            return home && dialog.isShowing() && started && !isFinishing() && owner == HeraldService.instance()
                    && !settingsPolicy.repair && activeEntitlements().knownFree() && !owner.previewInterrupted();
        }
        void refresh(String page) {
            home = "home".equals(page);
            boolean visible = ready();
            if (!visible && menuSample == this) closeDemo();
            options.setVisibility(visible ? View.VISIBLE : View.GONE);
        }
        void reset() {
            main.removeCallbacks(this);
            caption.setText(R.string.tips_sample);
        }
        @Override public void run() {
            if (menuSample != this) return;
            long elapsed = SystemClock.elapsedRealtime() - start;
            int frame = ShowcasePolicy.sceneFrame(elapsed);
            if (frame < 0 || !ready()) { closeDemo(); return; }
            caption.setText(scenes[SettingsModel.sceneLine(index, frame + 2)]);
            main.postDelayed(this, (frame == 2 ? 10_000 : (frame + 1) * 3300) - elapsed);
        }
    }

    // The TV editor works with a D-pad and touch. Clock/source changes refresh
    // the heading without moving focus or silently discarding an unsaved draft.
    private void viewingMode() {
        HeraldService owner = service;
        if (owner == null) return;
        ViewingEditor editor = owner.viewingEditor();
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        TextView status = heading(body, "", .020f, 0xff93e8d0, false);
        status.setPadding(0, 0, 0, sh(.012f));
        View preview = new View(this) {
            final android.graphics.Paint ink = new android.graphics.Paint();
            @Override protected void onDraw(android.graphics.Canvas canvas) {
                Map<String,Object> p = editor.preview();
                if (p == null) return;
                int w = getWidth(), h = getHeight();
                canvas.drawColor(0xff102039);
                ink.setColor(0xffefae56);
                for (Object item : (List<?>)p.get("zones")) {
                    Map<?,?> z = (Map<?,?>)item;
                    float left = w * ((Number)z.get("x")).floatValue() / 100;
                    float top = h * ((Number)z.get("y")).floatValue() / 100;
                    canvas.drawRect(left, top, left + w * ((Number)z.get("w")).floatValue() / 100,
                            top + h * ((Number)z.get("h")).floatValue() / 100, ink);
                }
                ink.setColor(0xff68d8c3);
                canvas.drawRect(0, h * (100 - ((Number)p.get("safe_bottom")).floatValue()) / 100, w, h, ink);
            }
        };
        LinearLayout.LayoutParams screen = new LinearLayout.LayoutParams(sh(.288f), sh(.162f));
        screen.gravity = Gravity.CENTER_HORIZONTAL;
        screen.bottomMargin = sh(.012f);
        body.addView(preview, screen);
        ScrollView scroll = new ScrollView(this);
        scroll.setFocusable(false);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list);
        body.addView(scroll, new LinearLayout.LayoutParams(-1, sh(.43f)));
        LinearLayout card = dialogCard(getString(R.string.view_title), false, body);
        Dialog dialog = createFramelessDialog(card);
        MenuSample examples = new MenuSample(dialog, owner, body, 0, 1);
        new EditorMenu(dialog, owner, list, status, examples) {
            @Override void draw(String focus) {
                list.removeAllViews();
                List<ViewingEditor.Row> entries = editor.rows();
                drawn = editor.page();
                status.setText(editor.status());
                examples.refresh(drawn);
                preview.setVisibility(editor.preview() == null ? View.GONE : View.VISIBLE);
                preview.invalidate();
                View target = null;
                for (ViewingEditor.Row row : entries) {
                    Button b = button(list, row.label + "    ·    " + row.value);
                    if (target == null || row.key.equals(focus)) target = b;
                    b.setOnClickListener(v -> choose(row.key, 1));
                    b.setOnKeyListener((v, code, event) -> {
                        if (code != KeyEvent.KEYCODE_DPAD_LEFT && code != KeyEvent.KEYCODE_DPAD_RIGHT) return false;
                        if (event.getAction() == KeyEvent.ACTION_DOWN && row.adjustable())
                            choose(row.key, code == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1);
                        return true;
                    });
                }
                if (target != null) target.requestFocus();
            }
            @Override boolean press(String key, int delta) { return editor.press(key, delta); }
            @Override String page() { return editor.page(); }
            @Override String statusText() { return editor.status(); }
            @Override List<String> lines() {
                List<String> out = new ArrayList<>();
                for (ViewingEditor.Row row : editor.rows()) out.add(row.label + "    ·    " + row.value);
                return out;
            }
        }.open();
    }

    /** A TV editor's dialog: a pressed row, Back, the one-second refresh and closing. */
    private abstract class EditorMenu implements Runnable {
        private final Dialog dialog;
        private final HeraldService owner;
        private final LinearLayout list;
        private final TextView status;
        private final MenuSample examples;
        String drawn;

        EditorMenu(Dialog dialog, HeraldService owner, LinearLayout list, TextView status, MenuSample examples) {
            this.dialog = dialog;
            this.owner = owner;
            this.list = list;
            this.status = status;
            this.examples = examples;
        }

        abstract boolean press(String key, int delta);
        abstract String page();
        abstract String statusText();
        abstract List<String> lines();
        abstract void draw(String focus);

        void choose(String key, int delta) {
            if (menuSample == examples) closeDemo();
            if (service != owner || !press(key, delta)) { dialog.dismiss(); return; }
            draw(page().equals(drawn) ? key : null);
        }

        @Override public void run() {
            if (!dialog.isShowing()) return;
            if (service != owner || isFinishing() || isDestroyed()) { dialog.dismiss(); return; }
            List<String> lines = lines();
            boolean stale = !page().equals(drawn) || lines.size() != list.getChildCount();
            for (int i = 0; !stale && i < lines.size(); i++)
                stale = !lines.get(i).contentEquals(((Button) list.getChildAt(i)).getText());
            if (stale) draw(null);
            else {
                status.setText(statusText());
                examples.refresh(page());
            }
            main.postDelayed(this, 1000);
        }

        void open() {
            dialog.setOnKeyListener((d, code, event) -> {
                if (code != KeyEvent.KEYCODE_BACK) return false;
                if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) choose("back", 1);
                return true;
            });
            dialog.setOnDismissListener(d -> {
                main.removeCallbacks(this);
                if (menuSample == examples) closeDemo();
            });
            presentFramelessDialog(dialog, Math.round(getResources().getDisplayMetrics().widthPixels * .58f), null);
            draw(null);
            main.postDelayed(this, 1000);
        }
    }

    private void cameraTours() {
        HeraldService owner = service;
        if (owner == null) return;
        TourEditor editor = owner.tourEditor();
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        TextView status = heading(body, "", .020f, 0xff93e8d0, false);
        status.setPadding(0, 0, 0, sh(.012f));
        ScrollView scroll = new ScrollView(this);
        scroll.setFocusable(false);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list);
        body.addView(scroll, new LinearLayout.LayoutParams(-1, sh(.50f)));
        LinearLayout card = dialogCard("Camera tours", false, body);
        Dialog dialog = createFramelessDialog(card);
        MenuSample examples = new MenuSample(dialog, owner, body, 2);
        new EditorMenu(dialog, owner, list, status, examples) {
            @Override void draw(String focus) {
                list.removeAllViews();
                List<TourEditor.Row> entries = editor.rows();
                drawn = editor.page();
                status.setText(editor.status());
                examples.refresh(drawn);
                View target = null;
                for (TourEditor.Row row : entries) {
                    Button b = button(list, row.label + "    ·    " + row.value);
                    if (target == null || row.key.equals(focus)) target = b;
                    b.setOnClickListener(v -> {
                        if (row.needsTextInput()) {
                            edit("Tour name", editor.draftName(), false, nextName -> {
                                editor.setDraftName(nextName);
                                draw(row.key);
                            });
                        } else {
                            choose(row.key, 1);
                        }
                    });
                    b.setOnKeyListener((v, code, event) -> {
                        if (code != KeyEvent.KEYCODE_DPAD_LEFT && code != KeyEvent.KEYCODE_DPAD_RIGHT) return false;
                        if (event.getAction() == KeyEvent.ACTION_DOWN && row.adjustable())
                            choose(row.key, code == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1);
                        return true;
                    });
                }
                if (target != null) target.requestFocus();
            }
            @Override boolean press(String key, int delta) { return editor.press(key, delta); }
            @Override String page() { return editor.page(); }
            @Override String statusText() { return editor.status(); }
            @Override List<String> lines() {
                List<String> out = new ArrayList<>();
                for (TourEditor.Row row : editor.rows()) out.add(row.label + "    ·    " + row.value);
                return out;
            }
        }.open();
    }

    private void showStyledListDialog(String title, String[] labels, boolean[] proFlags, int selectedIndex,
                                      IntConsumer onPick) {
        ScrollView scroll = new ScrollView(this);
        scroll.setFocusable(false);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setClipChildren(false);
        list.setPadding(sh(.004f), sh(.004f), sh(.004f), sh(.004f));
        scroll.addView(list);

        final Dialog[] holder = new Dialog[1];
        View focusTarget = null;
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            LinearLayout row = new LinearLayout(this) {
                @Override public CharSequence getAccessibilityClassName() { return Button.class.getName(); }
            };
            styleRow(row);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            boolean isSel = i == selectedIndex;
            boolean pro = proFlags != null && i < proFlags.length && proFlags[i];
            TextView tv = new TextView(this);
            styleText(tv);
            tv.setText(labels[i]);
            tv.setTextColor(isSel ? 0xff7fd0fa : TEXT);
            if (isSel) tv.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            row.addView(tv, new LinearLayout.LayoutParams(0, -2, 1f));
            if (pro) {
                row.addView(proBadge(true), new LinearLayout.LayoutParams(-2, -2));
            } else if (isSel) {
                View chk = IconViews.make(this, "mdi:check", sh(.022f), BLUE, null);
                if (chk != null) row.addView(chk, new LinearLayout.LayoutParams(sh(.024f), sh(.024f)));
            }
            row.setContentDescription(labels[i] + (pro ? ", Pro" : ""));
            row.setOnClickListener(v -> {
                if (holder[0] != null) holder[0].dismiss();
                act(() -> onPick.accept(idx));
            });
            list.addView(row);
            if (isSel || focusTarget == null) focusTarget = row;
        }
        int maxH = sh(.52f);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(-1, labels.length > 7 ? maxH : -2));
        holder[0] = showStyledDialog(title, false, scroll, getString(R.string.cancel), null, false, false, null);
        if (focusTarget != null) {
            final View target = focusTarget;
            target.post(target::requestFocus);
        }
    }

    private void promptProUpgrade(String reason) {
        ScrollView scroll = new ScrollView(this);
        scroll.setFocusable(false);
        scroll.setClipToPadding(false);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setClipChildren(false);
        body.setPadding(sh(.004f), sh(.002f), sh(.004f), sh(.004f));

        String headline = SettingsModel.proFeatureHeadline(reason);
        TextView hl = heading(body, headline, .024f, GOLD_TEXT, true);
        hl.setPadding(0, 0, 0, sh(.010f));

        String[] perks = new String[]{
                getString(R.string.pro_dash_info),
                getString(R.string.pro_controls_info),
                getString(R.string.pro_camera_info),
                getString(R.string.pro_remote_info),
                getString(R.string.pro_looks_info)
        };
        for (String perk : perks) {
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.HORIZONTAL);
            item.setGravity(Gravity.CENTER_VERTICAL);
            View dot = IconViews.make(this, "mdi:check-circle", sh(.020f), GOLD_MID, null);
            if (dot != null) {
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(sh(.024f), sh(.024f));
                dlp.rightMargin = sh(.010f);
                item.addView(dot, dlp);
            }
            TextView tv = new TextView(this);
            tv.setText(perk);
            tv.setTextColor(TEXT);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh(.0185f));
            tv.setLineSpacing(0f, 1.18f);
            item.addView(tv, new LinearLayout.LayoutParams(0, -2, 1f));
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(-1, -2);
            ilp.topMargin = sh(.005f);
            body.addView(item, ilp);
        }

        final Dialog[] upgradeDialog = new Dialog[1];
        LinearLayout previewRow = new LinearLayout(this);
        previewRow.setOrientation(LinearLayout.HORIZONTAL);
        previewRow.setClipChildren(false);
        LinearLayout.LayoutParams prp = new LinearLayout.LayoutParams(-1, -2);
        prp.topMargin = sh(.010f);
        body.addView(previewRow, prp);

        int showcaseStart = SettingsModel.proShowcaseIndexForReason(reason);
        Button previewLooks = button(previewRow, getString(R.string.preview_pro));
        previewLooks.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams plBtnLp = new LinearLayout.LayoutParams(0, sh(.056f), 1f);
        plBtnLp.rightMargin = sh(.010f);
        previewLooks.setLayoutParams(plBtnLp);
        previewLooks.setOnClickListener(v -> {
            if (!currentPreview(upgradeDialog[0])) return;
            closeDemo();
            previewProShowcase(showcaseStart, ProClient.SCREEN_LIMIT);
        });

        Button demo = button(previewRow, getString(R.string.demo_try));
        demo.setGravity(Gravity.CENTER);
        demo.setLayoutParams(new LinearLayout.LayoutParams(0, sh(.056f), 1f));
        demo.setOnClickListener(v -> {
            if (!currentPreview(upgradeDialog[0])) return;
            closeDemo();
            demoRoom();
        });

        TextView price = new TextView(this);
        price.setText(Entitlements.isPlayBuild()
                ? getString(R.string.play_once)
                : priceText(proPrice) + " · " + getString(R.string.pro_offline));
        price.setTextColor(MUTED);
        price.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh(.0185f));
        price.setLineSpacing(0f, 1.25f);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-1, -2);
        plp.topMargin = sh(.014f);
        body.addView(price, plp);
        scroll.addView(body, new ScrollView.LayoutParams(-1, -2));

        upgradeDialog[0] = showStyledDialog("Herald", true, scroll, getString(R.string.not_now),
                Entitlements.isPlayBuild() ? getString(R.string.view_pro) : getString(R.string.activate_phone), true, false,
                () -> openHeraldProSection(ProClient.SCREEN_LIMIT));
        watchPreview(upgradeDialog[0]);
    }
    private void act(Runnable action) {
        try { action.run(); }
        catch (Settings.Invalid e) {
            if ("id".equals(e.field)) feedback("Use 1–32 lowercase letters, digits or underscores.");
            else if ("compat.tvoverlay.allowed".equals(e.field)) feedback("Enter a trusted sender IP address or network range.");
            else feedback("Check the value for " + SettingsModel.fieldLabel(e.field.substring(e.field.lastIndexOf('.') + 1)) + ".");
        }
        catch (Api.Failure e) {
            if (e.status == 402) {
                promptProUpgrade(e.getMessage());
                return;
            }
            String reason = e.getMessage();
            if ("pairing in progress".equals(reason)) reason = "Pairing is already in progress.";
            if ("try later".equals(reason)) reason = "Try again in a minute";
            feedback(reason);
        }
    }
    private Button action(String label, Runnable run) {
        Button b = button(rows, label);
        bindLeftToRail(b);
        b.setOnClickListener(v -> act(run));
        return b;
    }
    private void confirm(String title, String message, String accept, Runnable apply) {
        TextView msg = new TextView(this);
        msg.setText(message);
        msg.setTextColor(MUTED);
        msg.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh(.0215f));
        msg.setLineSpacing(0f, 1.28f);
        showStyledDialog(title, false, msg, getString(R.string.cancel), accept, false, false, apply);
    }

    private void edit(String label, String value, boolean secret, Consumer<String> save) {
        EditText text = new EditText(this);
        text.setSingleLine();
        text.setTextColor(TEXT);
        text.setHintTextColor(SUBTLE);
        text.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh(.023f));
        text.setBackground(shapeStroke(0xff0e141d, BLUE));
        text.setPadding(sh(.018f), sh(.014f), sh(.018f), sh(.014f));
        if (secret) {
            text.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            text.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
            text.setSaveEnabled(false);
        }
        text.setText(value);
        text.setSelectAllOnFocus(true);
        Dialog dialog = showStyledDialog(label, false, text, getString(R.string.cancel), getString(R.string.save), false, false,
                () -> save.accept(text.getText().toString()));
        if (secret && dialog.getWindow() != null) dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        text.post(text::requestFocus);
    }

    private void cancelPendingSection() {
        if (pendingSection != null) {
            main.removeCallbacks(pendingSection);
            pendingSection = null;
        }
    }

    private void cancelPendingLooks() {
        lookGridGen++;
        pendingRowFocusTag = null;
        if (pendingLookBatch != null) {
            main.removeCallbacks(pendingLookBatch);
            pendingLookBatch = null;
        }
    }

    private void openSection(int index, int focus) {
        cancelPendingSection();
        if (index != section) {
            section = index;
            category = editingLook = integration = null;
            selectedClient = null;
            pickingLook = false;
            stopProPoll();
            if (contentScroll != null) contentScroll.scrollTo(0, 0);
        }
        render(focus);
    }

    private void refreshChrome() {
        boolean isPro = activeEntitlements().isPro();
        if (brandProBadge != null) brandProBadge.setVisibility(isPro ? View.VISIBLE : View.GONE);
        if (proTabBadge != null) proTabBadge.setVisibility(isPro ? View.GONE : View.VISIBLE);
        if (proTabActiveDot != null) proTabActiveDot.setVisibility(isPro ? View.VISIBLE : View.GONE);
        for (int i = 0; i < tabs.size(); i++) {
            boolean sel = i == section;
            tabs.get(i).setSelected(sel);
            tabs.get(i).setFocusedByDefault(sel);
            tabIndicators.get(i).setVisibility(sel ? View.VISIBLE : View.INVISIBLE);
            boolean isProTab = "Herald Pro".equals(SettingsModel.SECTIONS.get(i));
            tabLabels.get(i).setTypeface(Typeface.DEFAULT, sel ? Typeface.BOLD : Typeface.NORMAL);
            tabLabels.get(i).setTextColor(isProTab ? GOLD_TEXT : (sel ? 0xffffffff : TEXT));
        }
    }

    private void addFooterHint(String keycap, String labelText) {
        if (footerBar.getChildCount() > 0) {
            View spacer = new View(this);
            footerBar.addView(spacer, new LinearLayout.LayoutParams(sh(.026f), 1));
        }
        TextView key = new TextView(this);
        key.setText(keycap);
        key.setTextColor(0xffd7e4f2);
        key.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        key.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh(.0155f));
        key.setIncludeFontPadding(false);
        key.setPadding(sh(.009f), sh(.0035f), sh(.009f), sh(.0035f));
        GradientDrawable kbg = new GradientDrawable();
        kbg.setColor(0xff1e2937);
        kbg.setCornerRadius(sh(.006f));
        kbg.setStroke(Math.max(1, sh(.0012f)), 0x33ffffff);
        key.setBackground(kbg);
        footerBar.addView(key, new LinearLayout.LayoutParams(-2, -2));

        TextView desc = new TextView(this);
        desc.setText("  " + labelText);
        desc.setTextColor(MUTED);
        desc.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh(.0165f));
        desc.setIncludeFontPadding(false);
        footerBar.addView(desc, new LinearLayout.LayoutParams(-2, -2));
    }

    // Section names remain stable for saved state, permissions and navigation.
    private String sectionTitle(String name) {
        switch (name) {
            case "Setup": return getString(R.string.nav_setup);
            case "Pairing & clients": return getString(R.string.nav_pair);
            case "Looks": return getString(R.string.nav_looks);
            case "Categories": return getString(R.string.nav_categories);
            case "Display": return getString(R.string.nav_display);
            case "Remote": return getString(R.string.nav_remote);
            case "Sound & voice": return getString(R.string.nav_sound);
            case "Integrations": return getString(R.string.nav_integrations);
            case "Status": return getString(R.string.nav_status);
            case "About": return getString(R.string.nav_about);
            default: return name;
        }
    }

    private void updateFooter() {
        if (footerBar == null) return;
        footerBar.removeAllViews();
        String name = SettingsModel.SECTIONS.get(section);
        if (pickingLook) {
            addFooterHint("OK", getString(R.string.apply_look));
            addFooterHint(getString(R.string.back), getString(R.string.cancel));
        } else if ("Looks".equals(name) && editingLook == null) {
            addFooterHint("OK", getString(R.string.preview));
            addFooterHint(getString(R.string.hold_ok), getString(R.string.assign));
            addFooterHint(getString(R.string.back), getString(R.string.sidebar));
        } else if ("Herald Pro".equals(name)) {
            if (proCode != null || proBusy) {
                addFooterHint("OK", getString(R.string.select_action));
                addFooterHint(getString(R.string.back), getString(R.string.cancel_activation));
            } else if (!activeEntitlements().isPro()) {
                addFooterHint("OK", getString(R.string.select_action));
                addFooterHint(getString(R.string.back), getString(R.string.sidebar));
            } else {
                addFooterHint("OK", getString(R.string.select));
                addFooterHint(getString(R.string.back), getString(R.string.sidebar));
            }
        } else if ("Display".equals(name) || "Sound & voice".equals(name) || editingLook != null
                || category != null || integration != null) {
            addFooterHint("◀ ▶", getString(R.string.change));
            addFooterHint("OK", getString(R.string.edit_toggle));
            addFooterHint(getString(R.string.back), category != null || editingLook != null || integration != null ? getString(R.string.back) : getString(R.string.sidebar));
        } else {
            addFooterHint("OK", getString(R.string.select));
            addFooterHint(getString(R.string.back), getString(R.string.sidebar));
        }
    }

    private static final Object OPTIONS_TAG = new Object();
    /** Buy Herald Pro on the Google Play edition's Pro page. */
    private static final Object BUY_TAG = new Object();

    private String optionsKey() {
        if (integration != null) return "integration." + integration;
        String page = SettingsModel.SECTIONS.get(section);
        return editingLook != null || category != null ? page + ".editor" : page;
    }

    private boolean expanded() {
        return getSharedPreferences("settings_ui", MODE_PRIVATE).getBoolean(optionsKey(), false);
    }

    private boolean moreOptions() {
        String key = optionsKey();
        boolean open = expanded();
        String label = getString(key.equals("Status")
                ? (open ? R.string.fewer_details : R.string.more_details)
                : (open ? R.string.fewer_options : R.string.more_options));
        Button toggle = action(label + (open ? "  ▴" : "  ▾"), () -> {
            getSharedPreferences("settings_ui", MODE_PRIVATE).edit().putBoolean(key, !open).apply();
            render(-1);
            View replacement = rows.findViewWithTag(OPTIONS_TAG);
            if (replacement != null) replacement.requestFocus();
            else pendingRowFocusTag = OPTIONS_TAG;
        });
        toggle.setFocusableInTouchMode(true);
        toggle.setTag(OPTIONS_TAG);
        toggle.setTextColor(0xff9fd8f8);
        toggle.setContentDescription(label);
        return open;
    }

    private void render(int focus) {
        rendering = true;
        try { populate(focus); } finally { rendering = false; }
    }

    private void populate(int focus) {
        cancelPendingLooks();
        rows.removeAllViews();
        if (HeraldService.policyWarning)
            note("Herald could not verify this TV’s original Free limits. Check storage and retry setup.");
        setupListenerConnected = null;
        ntfyStatus = null;
        pairingStatus = null;
        ancsNote = null;
        statusViews.clear();
        shortcutStatus = null;
        String name = SettingsModel.SECTIONS.get(section);
        refreshChrome();
        if (!"Herald Pro".equals(name)) {
            TextView title = heading(rows, integration == null ? sectionTitle(name) : integration, .038f, TEXT, true);
            title.setPadding(0, 0, 0, sh(.012f));
        }
        if (!Setup.available(name, receiving)) line(getString(R.string.requires_receiving));
        else if ("Setup".equals(name)) setup();
        else if ("Herald Pro".equals(name)) heraldPro();
        else if ("About".equals(name)) diagnostics();
        else if (service == null) line("On".equals(receivingStatus) ? getString(R.string.start_in_setup) : receivingText());
        else switch (name) {
            case "Looks":
                if (editingLook == null) lookGrid();
                else customLook();
                break;
            case "Categories": categories(); break;
            case "Display":
                action(getString(R.string.view_title), this::viewingMode);
                action("Camera tours", this::cameraTours);
                groupHeading("Cards");
                group("display", "max_visible", "night_start", "night_end");
                groupHeading("HUD & status overlay");
                group("display", "chip_visibility", "hud_close_visibility", "hud_on_card", "hud_idle_timeout");
                action("Try HUD", () -> {
                    try { service.openHud(); finish(); }
                    catch (Api.Failure unavailable) { feedback(unavailable.getMessage()); }
                });
                groupHeading("Status chips");
                group("display", "chip_look", "chip_placement", "chip_layout", "chip_max_visible");
                groupHeading("Clock");
                group("display", "clock_enabled");
                if (Boolean.TRUE.equals(service.settings().display().get("clock_enabled"))) {
                    group("display", "clock_visibility", "clock_placement", "clock_font", "clock_size", "clock_color",
                            "clock_pill", "clock_date", "clock_seconds");
                }
                if (moreOptions()) {
                    groupHeading("Clock styling");
                    group("display", "clock_weight", "clock_format", "clock_stroke", "clock_shadow", "status_edge_inset");
                    groupHeading("Screen & protection");
                    group("display", "tint_color", "tint_opacity", "pixel_shift");
                    groupHeading("Card limits & video");
                    group("display", "dnd", "sticky_cap", "video_decoder");
                }
                break;
            case "Remote":
                groupHeading("Remote shortcut");
                monitorShortcut();
                groupHeading("Playback & buttons");
                group("display", "focus_while_playing");
                break;
            case "Sound & voice":
                group("audio", "volume_tv", "volume_speaker", "chime");
                if (!moreOptions()) break;
                group("audio", "speaker_at_night");
                voiceTest("TV", "tv");
                voiceTest("box speaker", "speaker");
                action("Chime test", () -> service.testChime((int)AnnounceSpec.audioSettings(service.settings()).get("volume_tv")));
                break;
            case "Pairing & clients": pairing(); break;
            case "Integrations": integrations(); break;
            case "Status":
                statusStart = rows.getChildCount();
                refreshStatus();
                moreOptions();
                break;
        }
        updateFooter();
        if (pairingStatus == null) secureCode(false);
        if (focus >= 0) {
            for (int i = Math.min(focus, rows.getChildCount()-1); i < rows.getChildCount() && i >= 0; i++) {
                View child = rows.getChildAt(i);
                if (focus == 0 && child.getTag() == OPTIONS_TAG) continue;
                if (child.requestFocus()) break;
            }
        }
    }

    private void groupHeading(String title) {
        TextView heading = heading(rows, title.toUpperCase(Locale.ROOT), .0165f, SUBTLE, true);
        heading.setLetterSpacing(0.08f);
        heading.setPadding(sh(.004f), sh(.018f), 0, sh(.004f));
    }

    private void integrations() {
        if (integration == null) {
            Map<String,Object> settings = service.settings().document();
            for (String name : SettingsModel.INTEGRATIONS) {
                Map<String,Object> config = "TvOverlay".equals(name) ? Compat.config(settings)
                        : Settings.object(settings.get(name.toLowerCase(Locale.ROOT)), name);
                boolean on = Boolean.TRUE.equals(config.get("enabled"));
                LinearLayout link = valueRow(name, on ? "On" : "Off", SettingsModel.help(name));
                replaceValue(link, statusPill(on ? "On" : "Off", on ? GREEN : MUTED, on ? GREEN_BG : 0x18ffffff, on ? 0x5566bb6a : 0));
                TextView chev = heading(link, "  ›", .026f, SUBTLE, false);
                chev.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                bindLeftToRail(link);
                link.setOnClickListener(v -> { integration = name; render(0); });
                link.setTag(name);
            }
        } else if ("MQTT".equals(integration)) {
            group("mqtt", "enabled", "host", "port", "tls", "username", "password_set");
            if (moreOptions()) group("mqtt", "base_topic", "discovery", "discovery_prefix", "commands");
        } else if ("ntfy".equals(integration)) ntfy();
        else compatibility();
    }

    private void voiceTest(String label, String output) {
        action("Voice test (" + label + ")", () -> test("announce", Json.fields(
                "text", "This is the Herald voice test.", "output", output)));
    }
    private void test(String cmd, Map<String,Object> body) {
        service.command(cmd, Json.stringify(body).getBytes(StandardCharsets.UTF_8));
    }
    private static String label(String name) {
        return name.substring(0, 1).toUpperCase(Locale.ROOT) + name.substring(1);
    }

    private Map<String,Object> lookCard(Look look) {
        return Json.fields("id", "herald-look-test", "title", label(look.name) + " Look",
                "message", "This is the " + look.name.toLowerCase(Locale.ROOT) + " look.",
                "look", look.id, "style", Json.fields("duration", 8));
    }

    private LookPreview preview(Look look, boolean thumbnail) {
        Map<String,Object> body = lookCard(look);
        Settings settings = service.settings();
        CardSpec spec;
        synchronized (settings) {
            if (!settings.hasLook(look.id)) body.remove("look");
            body.put("title", "Front door");
            body.put("message", "A package has arrived.");
            if (!thumbnail) body.put("buttons", Arrays.asList(
                    Json.fields("id", "view", "label", "View Camera"),
                    Json.fields("id", "dismiss", "label", "Dismiss", "action", "dismiss")));
            if (!look.style.containsKey("icon")) body.put("icon", "info");
            spec = new CardSpec(body, settings).preview(look);
        }
        return new LookPreview(this, spec, thumbnail);
    }

    private void showLookPreview(Look look, View tile) {
        dismissLookPreview();
        previewTile = tile;
        LookPreview previewView = preview(look, false);
        previewView.showSamples(look);
        FrameLayout overlay = new FrameLayout(this);
        overlay.addView(previewView, new FrameLayout.LayoutParams(-1, -1));
        boolean proLocked = !activeEntitlements().isPro() && Entitlements.isProBuiltinLook(look.id);
        if (proLocked) {
            LinearLayout banner = new LinearLayout(this);
            banner.setOrientation(LinearLayout.HORIZONTAL);
            banner.setGravity(Gravity.CENTER_VERTICAL);
            banner.setBackground(cardBox(0xeb141d28, 0xeb0d131c, 0xccE5B83B, .03f));
            banner.setPadding(sh(.022f), sh(.011f), sh(.024f), sh(.011f));
            TextView pb = proBadge(true);
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-2, -2);
            plp.rightMargin = sh(.012f);
            banner.addView(pb, plp);
            heading(banner, label(look.name) + " preview  ·  OK for Pro options  ·  Back to close",
                    .0205f, TEXT, false);
            FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(-2, -2,
                    (previewView.bannerAtTop() ? Gravity.TOP : Gravity.BOTTOM) | Gravity.CENTER_HORIZONTAL);
            blp.topMargin = blp.bottomMargin = sh(.034f);
            overlay.addView(banner, blp);
        }
        liveLookOverlay = overlay;
        FrameLayout content = findViewById(android.R.id.content);
        content.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
        overlay.setContentDescription(look.name + (proLocked ? " Pro Look preview. Press OK for Pro options or Back to close." : " preview. Back or OK to close."));
        overlay.setFocusableInTouchMode(true);
        Runnable onOk = () -> {
            dismissLookPreview();
            if (proLocked) promptProUpgrade("Herald Pro required for the " + look.id + " look");
        };
        overlay.setOnClickListener(v -> onOk.run());
        overlay.setOnKeyListener((v, key, event) -> {
            if (key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER ||
                    key == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) onOk.run();
                return true;
            }
            boolean arrow = key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT ||
                    key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_DOWN;
            if (arrow && event.getAction() == KeyEvent.ACTION_DOWN && previewView.moveSample(key, look)) {
                main.removeCallbacks(endPreview);
                main.postDelayed(endPreview, proLocked ? 12000 : 8000);
            }
            return arrow;
        });
        overlay.requestFocus();
        main.postDelayed(endPreview, proLocked ? 12000 : 8000);
    }

    private void dismissLookPreview() {
        main.removeCallbacks(endPreview);
        if (liveLookOverlay == null) return;
        // Removing the focused overlay can send focus to the first sidebar item.
        // Restore the source tile before Android searches for another destination.
        if (previewTile != null && previewTile.isAttachedToWindow()) previewTile.requestFocusFromTouch();
        ((FrameLayout)liveLookOverlay.getParent()).removeView(liveLookOverlay);
        liveLookOverlay = null;
        previewTile = null;
    }

    private void lookGrid() {
        boolean isPro = activeEntitlements().isPro();
        if (!pickingLook) {
            heading(rows, isPro
                    ? "All " + Look.BUILTIN_IDS.size() + " Looks available · OK to preview · Hold OK to assign"
                    : "OK to preview · Hold OK to assign · Gold marks Pro Looks",
                    .0195f, MUTED, false);
        }
        Settings settings = service.settings();
        int gap = Math.round(.012f * getResources().getDisplayMetrics().widthPixels);
        List<Map.Entry<Look, List<String>>> entries;
        synchronized (settings) {
            entries = new ArrayList<>(SettingsModel.lookTiles(settings).entrySet());
        }
        appendLookBatch(settings, entries, 0, isPro, gap, lookGridGen);
    }

    private boolean sidebarHasFocus() {
        for (View tab : tabs) if (tab.hasFocus()) return true;
        return false;
    }

    private void appendLookBatch(Settings settings, List<Map.Entry<Look, List<String>>> entries,
            int start, boolean isPro, int gap, int gen) {
        if (gen != lookGridGen || isFinishing() || service == null) return;
        int end = Math.min(start + LOOK_GRID_BATCH, entries.size());
        LinearLayout strip = null;
        int column = 0;
        for (int idx = start; idx < end; idx++) {
            if (column == 0) {
                strip = new LinearLayout(this);
                strip.setClipChildren(false);
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
                params.topMargin = gap;
                rows.addView(strip, params);
            }
            Map.Entry<Look, List<String>> entry = entries.get(idx);
            View tile = buildLookTile(settings, entry.getKey(), entry.getValue(), column, isPro);
            addGridCell(strip, tile, column, gap);
            if (pendingRowFocusTag != null && !sidebarHasFocus() && pendingRowFocusTag.equals(tile.getTag())) {
                pendingRowFocusTag = null;
                tile.requestFocus();
            }
            column = (column + 1) % 3;
        }
        if (end < entries.size()) {
            pendingLookBatch = () -> {
                pendingLookBatch = null;
                appendLookBatch(settings, entries, end, isPro, gap, gen);
            };
            main.post(pendingLookBatch);
            return;
        }
        while (column != 0) {
            addGridCell(strip, new View(this), column, gap);
            column = (column + 1) % 3;
        }
        if (pickingLook) return;
        boolean open = moreOptions();
        if (pendingRowFocusTag == OPTIONS_TAG && !sidebarHasFocus()) {
            pendingRowFocusTag = null;
            View toggle = rows.findViewWithTag(OPTIONS_TAG);
            if (toggle != null) toggle.requestFocus();
        }
        if (!open) return;
        note(settings.lookCapacity());
        action("New Look", this::newLook);
        for (Map.Entry<Look, List<String>> entry : entries) {
            Look look = entry.getKey();
            if (Look.builtin(look.id) == null)
                action("Edit " + look.name, () -> { editingLook = look.id; render(0); });
        }
    }

    private LinearLayout buildLookTile(Settings settings, Look look, List<String> assignedCategories,
            int colIdx, boolean isPro) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setDescendantFocusability(LinearLayout.FOCUS_BLOCK_DESCENDANTS);
        tile.setFocusable(true);
        tile.setTag(look.id);
        boolean proLocked = !isPro && Entitlements.isProBuiltinLook(look.id);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused},
                proLocked ? shapeStroke(0xff2c2414, GOLD_MID) : shape(0x2e3ba3e0, true));
        states.addState(new int[0], shapeStroke(0xff19212c, 0x14ffffff));
        tile.setBackground(states);
        int inset = sh(.007f);
        tile.setPadding(inset, inset, inset, sh(.009f));
        tile.setOnFocusChangeListener((v, focus) -> {
            scale(v, focus);
            if (focus && !rendering) pendingRowFocusTag = null;
        });
        String categories = String.join(", ", assignedCategories);
        String cleanName = label(look.name);
        tile.setContentDescription(cleanName + (proLocked ? ", Pro" : "")
                + (categories.isEmpty() ? "" : " · " + categories));

        FrameLayout thumbWrap = new FrameLayout(this);
        GradientDrawable clip = new GradientDrawable();
        clip.setColor(0xff101620);
        clip.setCornerRadius(sh(.009f));
        thumbWrap.setBackground(clip);
        thumbWrap.setClipToOutline(true);
        thumbWrap.addView(preview(look, true), new FrameLayout.LayoutParams(-1, -2));
        tile.addView(thumbWrap, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.setPadding(sh(.010f), sh(.008f), sh(.010f), 0);
        TextView titleView = heading(titleRow, cleanName, .022f, TEXT, true);
        titleView.setSingleLine();
        titleView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titleView.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1f));
        if (proLocked) {
            TextView pb = proBadge(true);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-2, -2);
            blp.leftMargin = sh(.008f);
            titleRow.addView(pb, blp);
        }
        tile.addView(titleRow, new LinearLayout.LayoutParams(-1, -2));

        TextView catView = heading(tile, categories.isEmpty() ? " " : categories, .016f,
                categories.isEmpty() ? SUBTLE : 0xff7ec4ec, false);
        catView.setSingleLine();
        catView.setPadding(sh(.010f), sh(.001f), sh(.010f), 0);
        catView.setEllipsize(android.text.TextUtils.TruncateAt.END);

        tile.setOnClickListener(v -> act(() -> {
            if (pickingLook) {
                settings.putCategory(category, Json.fields("look", look.id));
                pickingLook = false;
                render(0);
            } else showLookPreview(look, tile);
        }));
        if (!pickingLook) {
            tile.setOnLongClickListener(v -> { assignLook(look); return true; });
        }
        tile.setOnKeyListener(new View.OnKeyListener() {
            boolean held;
            public boolean onKey(View view, int key, KeyEvent event) {
                if (key == KeyEvent.KEYCODE_DPAD_LEFT && colIdx == 0) {
                    if (event.getAction() == KeyEvent.ACTION_DOWN) {
                        pendingRowFocusTag = null;
                        tabs.get(section).requestFocus();
                    }
                    return true;
                }
                if (pickingLook) return false;
                if (key != KeyEvent.KEYCODE_DPAD_CENTER && key != KeyEvent.KEYCODE_ENTER
                        && key != KeyEvent.KEYCODE_NUMPAD_ENTER) return false;
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    if (event.getRepeatCount() == 0) held = false;
                    if (event.isLongPress() && !held) {
                        held = true;
                        view.performLongClick();
                    }
                } else if (event.getAction() == KeyEvent.ACTION_UP && !held && !event.isCanceled())
                    view.performClick();
                return true;
            }
        });
        return tile;
    }

    private void addGridCell(LinearLayout strip, View cell, int column, int gap) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, 1);
        params.leftMargin = column == 0 ? 0 : gap;
        strip.addView(cell, params);
    }

    private void assignLook(Look look) {
        Settings settings = service.settings();
        List<Map<String,Object>> categories = settings.categories();
        String[] names = new String[categories.size()];
        for (int i = 0; i < names.length; i++) names[i] = (String)categories.get(i).get("name");
        showStyledListDialog("Use " + label(look.name) + " for category…", names, null, -1, i -> {
            String id = (String)categories.get(i).get("id");
            synchronized (settings) {
                if (!settings.categoryId(id).equals(id)) { feedback("Category no longer exists"); return; }
                settings.putCategory(id, Json.fields("look", look.id));
            }
            render(0);
            View tile = rows.findViewWithTag(look.id);
            if (tile != null) tile.requestFocus();
            else pendingRowFocusTag = look.id;
        });
    }

    private void newLook() {
        boolean isPro = activeEntitlements().isPro();
        String[] ids = Look.BUILTIN_IDS.toArray(new String[0]);
        String[] names = new String[ids.length];
        boolean[] proFlags = new boolean[ids.length];
        for (int i = 0; i < ids.length; i++) {
            names[i] = label(Look.builtin(ids[i]).name);
            proFlags[i] = !isPro && Entitlements.isProBuiltinLook(ids[i]);
        }
        showStyledListDialog("Copy a built-in Look", names, proFlags, -1, i -> {
            if (!isPro && Entitlements.isProBuiltinLook(ids[i])) {
                activeEntitlements().requirePro("the " + ids[i] + " look");
                return;
            }
            edit("New Look name", "", false, name -> act(() -> {
                Settings settings = service.settings();
                synchronized (settings) {
                    Set<String> taken = new HashSet<>();
                    for (Map<String,Object> row : settings.looks()) taken.add((String)row.get("id"));
                    String id = SettingsModel.newLookId(name, taken);
                    settings.copyBuiltinLook(id, name, ids[i]);
                    editingLook = id;
                }
                render(0);
            }));
        });
    }

    private void previewButtons(Map<String, Object> card) {
        card.put("buttons", Arrays.asList(Json.fields("id", "okay", "label", "OK", "action", "dismiss"),
                Json.fields("id", "close", "label", getString(R.string.close), "action", "dismiss")));
        test("card", card);
    }

    private void customLook() {
        Settings settings = service.settings();
        String id = editingLook;
        Look look = settings.look(id);
        if (look == null) { editingLook = null; render(0); return; }
        heading(rows, look.name, .028f, TEXT, true);
        if (!settings.availableLook(id)) note("Saved beyond this TV’s limit. Remove another Look or restore Pro to edit.");
        action("Preview buttons", () -> previewButtons(lookCard(look)));
        lookFields(settings, look, "background", "opacity", "corner", "button_style", "button_shape", "button_spacing", "focus_ring");
        if (!moreOptions()) return;
        motionControls(settings,look,null);
        lookFields(settings, look, "icon", "icon_color", "chip_shape", "chip_size", "chip_padding", "chip_gap",
                "backdrop_color", "backdrop_opacity");
        lookFields(settings, look, "font", "font_weight", "text_size", "title_color", "text_color", "title_weight",
                "label", "text_align", "max_lines", "padding", "image_position", "progress_bar");
        typographyControls(settings, look, null, look.style);
        groupHeading("Patterns and stripes");
        lookFields(settings, look, SurfaceDetails.CARD.keySet().toArray(new String[0]));
        lookFields(settings, look, SurfaceDetails.DEFAULTS.keySet().toArray(new String[0]));
        groupHeading("Frame and controls");
        lookFields(settings, look, "width", "border_color", "border", "shadow", "glow", "accent_style",
                "blur", "surface", "gradient_stops", "frame_accent", "edge_glow",
                "camera_header", "live_badge", "live_badge_color", "camera_buttons", "camera_icon_buttons", "camera_icon_opacity",
                "wall_labels", "media_fit",
                "button_background", "button_text_color", "button_focus_background", "button_focus_text_color",
                "button_border", "button_border_color", "button_focus_border_color");
        lookFields(settings, look, Style.CHIP_FOCUS_DEFAULTS.keySet().toArray(new String[0]));
        action("Delete Look", () -> confirm("Delete " + look.name + "?", "Categories that use this Look will switch to their fallback.",
                "Delete", () -> { settings.deleteLook(id); editingLook = null; render(0); }));
    }

    private static String presetName(String key, String value) {
        if ("edge_margin".equals(key)) return value + "%";
        if (value.startsWith("slide_")) {
            String edge = value.substring(6).replace("_fade","");
            String name = edge.equals("auto") ? "Slide automatically" :
                    ("transition_in".equals(key) ? "Slide from " : "Slide to ") + edge;
            return name + (value.endsWith("_fade") ? " + fade" : "");
        }
        if (value.equals("none") && key.equals("transition_out")) return "Disappear instantly";
        if (value.equals("morph")) return "Smooth resize";
        if (value.equals("morph_fade")) return "Smooth resize + fade";
        if (value.equals("ticker")) return "Scroll long text";
        return label(value.replace("_fade"," + fade").replace('_',' '));
    }

    private void motionControls(Settings settings, Look look, String category) {
        groupHeading("Motion");
        Map<String,Object> saved = look != null ? look.style : java.util.Collections.emptyMap();
        if (category != null) {
            for (Map<String,Object> row : settings.categories())
                if (category.equals(row.get("id"))) saved = Settings.object(row.get("style"),"style");
        }
        Map<String,String> labels = new LinkedHashMap<>();
        labels.put("transition_in","Arrive"); labels.put("transition_out","Leave");
        labels.put("attention_animation","Attention"); labels.put("transition_expand","Expand");
        labels.put("transition_minimize","Minimize"); labels.put("text_animation","Text scrolling");
        labels.put("transition_stream","Switch camera");
        labels.put("ticker_speed","Scroll speed");
        labels.put("edge_margin","Screen edge margin");
        for (String key : labels.keySet()) {
            Object inherited;
            if (look == null) inherited = settings.inheritedMotion(category,key);
            else {
                Map<String,Object> sparse = new LinkedHashMap<>(look.style);
                sparse.remove(key);
                inherited = settings.resolve("general",sparse).fields.get(key);
            }
            String title = labels.get(key);
            String[] ids = "edge_margin".equals(key) ? "0 1 2 3 4 5 6 7 8 9 10".split(" ")
                    : ((String)MotionPresets.OPTIONS.get(key)).split(" ");
            String[] choices = new String[ids.length+1];
            choices[0] = "Inherit (" + presetName(key,inherited.toString()) + ")";
            for (int n=0;n<ids.length;n++) choices[n+1] = presetName(key,ids[n]);
            int selected = saved.containsKey(key) ? java.util.Arrays.asList(ids).indexOf(saved.get(key).toString())+1 : 0;
            int index = rows.getChildCount();
            valueRow(title,choices[selected],null).setOnClickListener(v ->
                    showStyledListDialog(title, choices, null, selected, which -> {
                        Object next = which == 0 ? null : "edge_margin".equals(key) ? Integer.valueOf(ids[which-1]) : ids[which-1];
                        if (look != null) {
                            Look current = settings.look(look.id);
                            if (current == null) return;
                            Map<String,Object> values = new LinkedHashMap<>(current.style);
                            if (next == null) values.remove(key); else values.put(key,next);
                            settings.putLook(look.id,Json.fields("name",current.name,"style",values));
                        } else settings.putCategory(category,Json.fields("style",Json.fields(key,next)));
                        render(index);
                    }));
        }
        action("Preview motion", () -> showStyledListDialog("Preview motion",
                new String[]{"Card and scrolling text","Expand and minimize"}, null, -1,
                which -> motionPreview(settings,look,category,which == 1)));
    }

    /** The dialog width and screen-shaped scene height for a preview at most {@code maxSceneH} high. */
    private int[] previewSize(int maxSceneH) {
        android.util.DisplayMetrics screen = getResources().getDisplayMetrics();
        int pad = sh(.032f);
        int width = Math.round(screen.widthPixels * .62f);
        int sceneH = Math.round((float) Math.max(1, width - pad * 2) * screen.heightPixels / Math.max(1, screen.widthPixels));
        if (sceneH > maxSceneH) {
            sceneH = maxSceneH;
            width = Math.round((float) sceneH * screen.widthPixels / Math.max(1, screen.heightPixels)) + pad * 2;
        }
        return new int[]{width, sceneH};
    }

    private void motionPreview(Settings settings, Look look, String category, boolean resize) {
        Map<String,Object> sample = Json.fields("category", category == null ? "general" : category,
                "title","Community bulletin","message","The planetarium opens at seven. Join the winter sky tour, "
                + "then visit the main hall for a telescope demonstration and the full evening schedule.");
        if (look != null) sample.put("look",look.id);
        if (resize) {
            // LookPreview constructs the camera layout without starting any media request.
            sample.put("video",Json.fields("url","https://preview.invalid/camera"));
            sample.put("buttons",java.util.Collections.singletonList(Json.fields("id","expand","label","Expand","action","expand")));
        }
        LookPreview scene = new LookPreview(this,new CardSpec(sample,settings),false);
        int[] size = previewSize(sh(.58f));
        int width = size[0], sceneH = size[1];
        scene.setLayoutParams(new LinearLayout.LayoutParams(-1, sceneH));

        LinearLayout card = dialogCard("Preview motion", false, scene);
        LinearLayout btnRow = dialogButtonRow(card);
        final Dialog[] holder = new Dialog[1];
        dialogSecondaryButton(btnRow, getString(R.string.close), sh(.014f), () -> {
            if (holder[0] != null) holder[0].dismiss();
        });
        dialogSecondaryButton(btnRow, "Leave", sh(.014f), () -> scene.leave(() -> {
            if (holder[0] != null && holder[0].isShowing()) holder[0].dismiss();
        }));
        final LinearLayout[] primaryRef = new LinearLayout[1];
        String primaryLabel = resize ? (scene.isExpanded() ? "Minimize" : "Expand") : "Replay";
        LinearLayout primaryBtn = accentCtaButton(btnRow, null, primaryLabel, false, () -> {
            if (resize) setCtaLabel(primaryRef[0], scene.toggleSize() ? "Minimize" : "Expand");
            else scene.arrive();
        });
        primaryBtn.setLayoutParams(new LinearLayout.LayoutParams(-2, sh(.054f)));
        primaryRef[0] = primaryBtn;

        Dialog dialog = createFramelessDialog(card);
        holder[0] = dialog;
        dialog.setOnShowListener(ignored -> scene.arrive());
        presentFramelessDialog(dialog, width, primaryBtn);
    }

    private void typographyControls(Settings settings, Look look, String categoryId, Map<String,Object> saved) {
        groupHeading("Individual typography");
        Map<String,Object> card = look == null ? settings.effective(categoryId)
                : settings.resolve("general", look.id, null).fields;
        for (String role : new String[]{"title", "body", "button", "chip"}) {
            if (categoryId != null && role.equals("chip")) continue;
            Map<String,Object> effective = role.equals("chip") ? settings.chipVisual(look.id) : card;
            String title = role.equals("body") ? "Message" : role.equals("button") ? "Button labels"
                    : role.equals("chip") ? "Chip text" : "Title";
            int index = rows.getChildCount();
            LinearLayout row = valueRow(title, SettingsModel.typeSummary(saved, role) + "  ›",
                    null, !activeEntitlements().isPro());
            bindLeftToRail(row);
            row.setOnClickListener(v -> act(() -> typographyPicker(title, role, effective, saved, patch -> {
                synchronized (settings) {
                    if (look == null) {
                        settings.putCategory(categoryId, Json.fields("style", patch));
                    } else {
                        Look current = settings.look(look.id);
                        if (current == null) throw new Api.Failure(404, "unknown look");
                        Map<String,Object> style = new LinkedHashMap<>(current.style);
                        patch.forEach((key, value) -> {
                            if (value == null) style.remove(key);
                            else style.put(key, value);
                        });
                        settings.putLook(look.id, Json.fields("name", current.name, "style", style));
                    }
                }
                render(index);
            })));
        }
    }

    /** A local preview only. The usual Look/category validation checks the tier on Save. */
    private void typographyPicker(String title, String role, Map<String,Object> effective,
            Map<String,Object> saved, Consumer<Map<String,Object>> save) {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(sh(.004f), sh(.006f), sh(.004f), sh(.006f));
        String example = role.equals("body") ? "A package has arrived." : role.equals("button")
                ? "Remind me" : role.equals("chip") ? "Porch light" : "Front door";
        TextView sample = heading(panel, example, .03f, TEXT, false);
        sample.setMaxLines(2);
        sample.setEllipsize(android.text.TextUtils.TruncateAt.END);
        sample.setPadding(0, 0, 0, sh(.010f));
        Map<String,Object> style = new LinkedHashMap<>(effective);
        style.putAll(saved);
        String[] keys = {role + "_font", role + "_font_weight", role + "_text_scale"};
        String[] labels = {"Font", "Weight", "Size"};
        Map<String,Object> patch = new LinkedHashMap<>();
        Runnable preview = () -> {
            boolean bold = role.equals("button") || role.equals("title") && "bold".equals(style.get("title_weight"));
            Typography type = new Typography(style, role, bold);
            sample.setTypeface(Fonts.face(type.font, type.weight));
            sample.setTextSize(TypedValue.COMPLEX_UNIT_PX, type.size(Typography.baseSize(style, role, sh(1f))));
        };
        View firstPicker = null;
        for (int i = 0; i < keys.length; i++) {
            String key = keys[i];
            Object initial = style.get(key);
            List<Object> values = new ArrayList<>();
            if (key.endsWith("_text_scale")) {
                for (int n = Typography.MIN; n <= Typography.MAX; n += Typography.STEP) values.add(n);
            } else {
                values.add("inherit");
                if (key.endsWith("_font")) values.addAll(choices("font", "sans"));
                else values.addAll(Arrays.asList(FontNames.WEIGHTS.split(" ")));
                if (!values.contains(initial)) values.add(initial);
            }
            List<String> names = new ArrayList<>();
            for (Object option : values) names.add(option.equals("inherit") ? "Use shared setting"
                    : option instanceof Integer ? option + "%" : label(option.toString()));
            heading(panel, labels[i], .018f, MUTED, false);
            android.widget.Spinner picker = new android.widget.Spinner(this);
            picker.setContentDescription(title + " " + labels[i]);
            picker.setAdapter(new android.widget.ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, names));
            picker.setSelection(values.indexOf(initial));
            picker.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
                public void onNothingSelected(android.widget.AdapterView<?> parent) { }
                public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) {
                    Object next = values.get(position);
                    if (next.equals(initial)) patch.remove(key);
                    else patch.put(key, next);
                    style.put(key, next);
                    preview.run();
                }
            });
            panel.addView(picker);
            if (firstPicker == null) firstPicker = picker;
        }
        if (!activeEntitlements().isPro())
            heading(panel, "Preview for free. Saving custom typography requires Pro.", .018f, MUTED, false);
        ScrollView scroll = new ScrollView(this);
        scroll.setFocusable(false);
        scroll.addView(panel);

        LinearLayout card = dialogCard(title, false, scroll);
        LinearLayout btnRow = dialogButtonRow(card);
        final Dialog[] holder = new Dialog[1];
        dialogSecondaryButton(btnRow, getString(R.string.cancel), sh(.014f), () -> {
            if (holder[0] != null) holder[0].dismiss();
        });
        dialogSecondaryButton(btnRow, "Reset", sh(.014f), () -> {
            if (holder[0] != null) holder[0].dismiss();
            act(() -> save.accept(Json.fields(keys[0], null, keys[1], null, keys[2], null)));
        });
        LinearLayout saveBtn = accentCtaButton(btnRow, null, getString(R.string.save), false, () -> {
            if (holder[0] != null) holder[0].dismiss();
            if (!patch.isEmpty()) save.accept(patch);
        });
        saveBtn.setLayoutParams(new LinearLayout.LayoutParams(-2, sh(.054f)));

        Dialog dialog = createFramelessDialog(card);
        holder[0] = dialog;
        int width = Math.round(getResources().getDisplayMetrics().widthPixels * .46f);
        presentFramelessDialog(dialog, width, firstPicker);
        firstPicker.post(firstPicker::requestFocus);
        preview.run();
    }

    private void lookFields(Settings settings, Look look, String... fields) {
        for (String key : fields) {
            if ("gradient_stops".equals(key) && !showStops(look.style)) continue;
            Object value = look.style.getOrDefault(key, Look.BASE.get(key));
            field(key, value, next -> {
                synchronized (settings) {
                    Look current = settings.look(look.id);
                    if (current == null) throw new Api.Failure(404, "unknown look");
                    Map<String,Object> style = new LinkedHashMap<>(current.style);
                    style.put(key, next);
                    settings.putLook(look.id, Json.fields("name", current.name, "style", style));
                }
            }, choices(key, value));
        }
    }

    private void categories() {
        Settings settings = service.settings();
        for (Map<String,Object> item : settings.categories()) {
            String id = (String)item.get("id");
            if (category == null) {
                String name = item.get("name").toString();
                String rowTitle = name.equalsIgnoreCase(id) ? name : name + " (" + id + ")";
                Look assigned = settings.look((String)item.get("look"));
                String lookLabel = assigned == null ? String.valueOf(item.get("look")) : label(assigned.name);
                boolean announce = Boolean.TRUE.equals(item.get("announce"));
                Map<String,Object> eff = Settings.object(item.get("effective"), "effective");
                LinearLayout row = valueRow(rowTitle, lookLabel, null);
                Object accentRaw = eff.get("accent");
                int accentColor = BLUE;
                if (accentRaw instanceof String && Style.validColor(accentRaw)) {
                    try { accentColor = Color.parseColor((String)accentRaw); } catch (Exception ignored) { }
                }
                View dot = new View(this);
                GradientDrawable dotBg = new GradientDrawable();
                dotBg.setShape(GradientDrawable.OVAL);
                dotBg.setColor(accentColor);
                dot.setBackground(dotBg);
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(sh(.014f), sh(.014f));
                dlp.rightMargin = sh(.014f);
                row.addView(dot, 0, dlp);
                if (announce) {
                    TextView speakPill = statusPill("Speak", 0xff8ed0f7, 0x243ba3e0, 0x443ba3e0);
                    LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-2, -2);
                    slp.leftMargin = sh(.012f);
                    row.addView(speakPill, slp);
                }
                TextView chev = heading(row, "  ›", .026f, SUBTLE, false);
                chev.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                row.setContentDescription(rowTitle + ", Look " + lookLabel + (announce ? ", speaks aloud" : ""));
                bindLeftToRail(row);
                row.setOnClickListener(v -> { category = id; render(0); });
                row.setTag(id);
            } else if (category.equals(id)) {
                if (pickingLook) { lookGrid(); return; }
                heading(rows, (String)item.get("name"), .028f, TEXT, true);
                Look assigned = settings.look((String)item.get("look"));
                String lookLabel = assigned == null ? String.valueOf(item.get("look")) : label(assigned.name);
                LinearLayout lookRow = valueRow("Look", lookLabel + "  ›", "Choose a style for cards in this category.");
                bindLeftToRail(lookRow);
                lookRow.setOnClickListener(v -> { pickingLook = true; render(0); });
                field("Speak cards aloud", item.get("announce"), value -> settings.putCategory(id, Json.fields("announce", value)),
                        Arrays.asList(false, true));
                Map<String,Object> effective = Settings.object(item.get("effective"), "effective");
                categoryFields(settings, id, effective, "sound");
                action("Preview buttons", () -> previewButtons(Json.fields("title", item.get("name") + " test",
                        "category", id, "style", Json.fields("duration", 8))));
                action("Send test", () -> test("card", Json.fields("category", id, "title", item.get("name") + " test",
                        "message", "This is a test card.")));
                categoryFields(settings, id, effective, "placement", "size", "duration", "button_style", "button_shape", "button_spacing", "focus_ring");
                if (!moreOptions()) return;
                motionControls(settings,null,id);
                categoryFields(settings, id, effective, "icon", "icon_color", "backdrop_color", "backdrop_opacity");
                categoryFields(settings, id, effective, "accent", "width", "corner", "border", "opacity", "padding",
                        "blur", "surface", "gradient_stops", "frame_accent", "edge_glow", "sound_volume", "video_sound",
                        "audio_focus", "focus_while_shown",
                        "font", "font_weight", "text_size", "title_color", "text_color", "label",
                        "text_align", "max_lines", "image_position", "progress_bar",
                        "camera_header", "live_badge", "live_badge_color", "camera_buttons", "camera_icon_buttons", "camera_icon_opacity",
                "wall_labels", "media_fit",
                        "button_background", "button_text_color", "button_focus_background", "button_focus_text_color",
                        "button_border", "button_border_color", "button_focus_border_color");
                groupHeading("Patterns and stripes");
                categoryFields(settings, id, effective, SurfaceDetails.CARD.keySet().toArray(new String[0]));
                categoryFields(settings, id, effective, SurfaceDetails.DEFAULTS.keySet().toArray(new String[0]));
                typographyControls(settings, null, id, Settings.object(item.get("style"), "style"));
                action("Reset to default", () -> confirm("Reset " + item.get("name") + "?",
                        "Restore the default Look, speech and appearance.", "Reset", () -> {
                    synchronized (settings) {
                        Map<String,Object> removals = Json.fields();
                        for (Map<String,Object> current : settings.categories()) {
                            if (id.equals(current.get("id")))
                                for (String key : Settings.object(current.get("style"), "style").keySet()) removals.put(key, null);
                        }
                        Category base = Category.base(id);
                        settings.putCategory(id, Json.fields("look", base.look, "announce", base.announce, "style", removals));
                    }
                    render(0);
                }));
                if (!Category.isBuiltin(id)) action("Delete category", () -> confirm("Delete " + item.get("name") + "?",
                        "Remove this custom category and its settings.", "Delete",
                        () -> { settings.deleteCategory(id); category = null; render(0); }));
                return;
            }
        }
        if (category != null) { category = null; render(0); return; }
        if (!moreOptions()) return;
        action("Add category", () -> edit("New category ID", "", false, id -> {
            synchronized (settings) {
                if (settings.categoryId(id).equals(id)) { feedback("Category already exists"); return; }
                settings.putCategory(id, Json.fields("name", id));
            }
            category = id;
            render(0);
        }));
    }
    private void categoryFields(Settings settings, String id, Map<String,Object> effective, String... keys) {
        for (String key : keys) {
            if ("gradient_stops".equals(key) && !showStops(effective)) continue;
            Object value = effective.get(key);
            List<Object> options = key.equals("border") ? Arrays.asList("none", "thin") : choices(key, value);
            field(key, value, next -> settings.putCategory(id, Json.fields("style", Json.fields(key, next))), options);
        }
    }

    private void group(String group, String... keys) {
        Map<String,Object> values = Settings.object(service.settings().document().get(group), group);
        for (String key : keys) {
            if (key.equals("password_set")) {
                String label = (boolean)values.get(key) ? "Password (set)" : "Password (unset)";
                int row = rows.getChildCount();
                action(label, () -> edit("MQTT password", "", true, value -> {
                    service.changeSettings(Json.fields("mqtt", Json.fields("password", value)));
                    render(row);
                }));
            } else field(key, values.get(key), value -> service.changeSettings(Json.fields(group, Json.fields(key, value))));
        }
    }

    private void ntfySetting(String key, Object value) {
        service.changeSettings(Json.fields("ntfy", Json.fields(key, value)));
    }

    private void ntfy() {
        Settings settings = service.settings();
        Map<String,Object> group = Settings.object(settings.document().get("ntfy"), "ntfy");
        field("Enabled", group.get("enabled"), value -> ntfySetting("enabled", value));
        field("Server", group.get("server"), value -> ntfySetting("server", value));
        boolean hasToken = Boolean.TRUE.equals(group.get("token_set"));
        action("Token    " + (hasToken ? "set" : "unset"), () -> edit("Token", "", true, value -> {
            synchronized (settings) {
                if (!group.get("server").equals(settings.ntfyPrivate().get("server"))) {
                    feedback("Server changed. Open Token again to enter the new server’s token.");
                } else ntfySetting("token", value);
            }
            render(0);
        }));
        if (hasToken) action("Clear token", () -> { ntfySetting("token", null); render(0); });

        ntfyStatus = line("Status    " + service.ntfyStatus());
        List<Object> categories = new ArrayList<>(), looks = new ArrayList<>();
        looks.add("Use category Look");
        for (Map<String,Object> row : settings.categories()) categories.add(row.get("id"));
        for (Map<String,Object> row : settings.looks()) looks.add(row.get("id"));
        for (Map<String,Object> topic : Settings.topics(group)) {
            String name = (String)topic.get("topic");
            field("Topic", name, value -> editTopic(name, "topic", value));
            field("Label", topic.get("label"), value -> editTopic(name, "label", value));
            field("Category", topic.get("category"), value -> editTopic(name, "category", value), categories);
            Object look = topic.get("look");
            field("Look", look == null ? looks.get(0) : look,
                    value -> editTopic(name, "look", value.equals(looks.get(0)) ? null : value), looks);
            field("Speak priority 5", topic.get("speak"), value -> editTopic(name, "speak", value));
            action("Remove topic", () -> { editTopic(name, null, null); render(0); });
        }
        if (Settings.topics(group).size() < 4) action("Add topic", () -> edit("Topic", "", false, name -> {
            editTopic(null, "topic", name);
            render(0);
        }));
        if (moreOptions()) field("Catch-up (seconds)", group.get("catch_up"), value -> ntfySetting("catch_up", value));
    }

    private void editTopic(String name, String key, Object value) {
        Settings settings = service.settings();
        synchronized (settings) {
            List<Map<String,Object>> list = new ArrayList<>(Settings.topics(settings.ntfyPrivate()));
            if (name == null) list.add(Json.fields(key, value));
            else {
                int i = 0;
                while (i < list.size() && !name.equals(list.get(i).get("topic"))) i++;
                if (i == list.size()) { feedback("Topic changed"); return; }
                if (key == null) list.remove(i);
                else {
                    Map<String,Object> row = new LinkedHashMap<>(list.get(i));
                    row.put(key, value);
                    list.set(i, row);
                }
            }
            ntfySetting("topics", list);
        }
    }

    private void compatibility() {
        Settings settings = service.settings();
        Map<String,Object> cfg = Compat.config(settings.document());
        List<String> senders = new ArrayList<>();
        for (Object address : (List<?>)cfg.get("allowed")) senders.add((String)address);
        field("Allowed senders (comma-separated)", String.join(", ", senders), value -> {
            List<String> allowed = new ArrayList<>();
            String raw = ((String)value).trim();
            if (!raw.isEmpty()) {
                for (String part : raw.split(",", -1)) allowed.add(part.trim());
            }
            saveCompat("allowed", allowed);
        });
        field("enabled", cfg.get("enabled"), value -> {
            if (Boolean.TRUE.equals(value) && senders.isEmpty()) feedback("Add an allowed sender first.");
            else saveCompat("enabled", value);
        });
        if (!moreOptions()) return;
        field("port", cfg.get("port"), value -> saveCompat("port", value));
        List<Object> ids = new ArrayList<>();
        for (Map<String,Object> item : settings.categories()) ids.add(item.get("id"));
        field("category", cfg.get("category"), value -> saveCompat("category", value), ids);
    }

    private void saveCompat(String key, Object value) {
        service.changeSettings(Json.fields("compat", Json.fields("tvoverlay", Json.fields(key, value))));
    }

    private void pairing() {
        Auth auth = service.auth();
        if (selectedClient != null) {
            line(selectedClient.name);
            line(PairingWindow.roleLabel(this, selectedClient.role));
            Auth.Client client = selectedClient;
            action(getString(R.string.remove_client), () -> confirm(getString(R.string.remove_title, client.name), getString(R.string.remove_help),
                    getString(R.string.remove), () -> { auth.remove(client); service.onClientRemoved(); selectedClient = null; render(0); }));
            return;
        }
        if (!service.settings().pairingAllowed()) group("pairing", "allowed");
        action(getString(R.string.connect_phone), this::phoneInstructions);
        action(getString(R.string.pair_app), () -> { auth.startTv(); updatePairing(); });
        pairingStatus = line("");
        pairingStatus.setSaveEnabled(false);
        pairingFingerprint = line("");
        pairingFingerprint.setSingleLine(false);
        pairingFingerprint.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        lastPairing = auth.pairedName();
        updatePairing();
        action(getString(R.string.shared_cameras, service.cameraProfiles().summaries().size()), this::phoneCameras);
        action("Camera tours", this::cameraTours);
        action(getString(R.string.phone_look), this::reviewPhoneLook);
        iphoneAlerts();
        if (service.awayVisible()) heraldAnywhere();
        for (Auth.Client c : auth.localClients())
            action(c.name + " · " + PairingWindow.roleLabel(this, c.role), () -> { selectedClient = c; render(0); }).setTag(c.name);
        if (service.settings().pairingAllowed() && moreOptions()) group("pairing", "allowed");
    }

    /** Off until the owner turns it on here or from a Manager phone. Android 12 and later also ask for Nearby devices. */
    private void iphoneAlerts() {
        boolean on = Boolean.TRUE.equals(service.settings().ancs().get("enabled"));
        boolean permitted = AncsBridge.permitted(this);
        int index = rows.getChildCount();
        LinearLayout row = valueRow(getString(R.string.ancs_label), getString(on ? R.string.on : R.string.off),
                getString(R.string.ancs_info));
        replaceValue(row, toggleSwitch(on));
        bindLeftToRail(row);
        row.setOnClickListener(v -> act(() -> {
            if (!on && !permitted) requestPermissions(AncsBridge.permissions(), ANCS_PERMISSIONS);
            else setAncs(!on, index);
        }));
        if (!on) return;
        if (!permitted) action("Allow nearby devices", () -> requestPermissions(AncsBridge.permissions(), ANCS_PERMISSIONS));
        ancsNote = note("");
        updateAncs();
    }

    private void setAncs(boolean on, int focus) {
        service.changeSettings(Json.fields("ancs", Json.fields("enabled", on)));
        render(focus);
    }

    /** Shown only once a pass is stored or the service is on; the remote can turn it off, never on. */
    private void heraldAnywhere() {
        String st = service.awayState();
        String label;
        switch (st) {
            case "on": label = getString(R.string.on); break;
            case "ended": label = getString(R.string.away_state_ended); break;
            case "unavailable": label = getString(R.string.away_state_unavailable); break;
            default: label = getString(R.string.off); break;
        }
        int index = rows.getChildCount();
        LinearLayout row = valueRow(getString(R.string.away_label), label, null);
        bindLeftToRail(row);
        if (!"off".equals(st)) {
            row.setOnClickListener(v -> confirm(getString(R.string.away_off_title), getString(R.string.away_off_help),
                    getString(R.string.away_turn_off), () -> service.turnOffAway(() -> runOnUiThread(() -> render(index)))));
        }
    }

    private void updateAncs() {
        nextAncs = android.os.SystemClock.uptimeMillis() + 1000;
        String status = SettingsModel.ancsStatus(service.ancsStatus(), service.settings().ancs(), Build.VERSION.SDK_INT >= 31);
        if (!status.contentEquals(ancsNote.getText())) ancsNote.setText(status);
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        if (request != ANCS_PERMISSIONS || service == null) return;
        if (!AncsBridge.permitted(this)) {
            feedback("Herald needs Nearby devices to reach an iPhone. Allow it under Android Settings → Apps → Herald → Permissions.");
            return;
        }
        act(() -> {
            service.refreshAncs();
            setAncs(true, rows.indexOfChild(rows.getFocusedChild()));
        });
    }

    private void reviewPhoneLook() {
        PhoneLooks queue = service.phoneLooks();
        PhoneLooks.Offer offer = queue.current();
        if (offer == null) {
            feedback("In Herald Companion, choose TVs → Import a Look. Review it here within two minutes.");
            return;
        }
        PhoneLooks.Review shown = queue.review(offer);
        String[] choices = { "Preview on this TV", shown.rule.canSave() ? shown.action() : "Why can’t I save?",
                "Discard this request" };
        showStyledListDialog(offer.look.name, choices, null, 0, which -> {
            if (service == null || service.phoneLooks() != queue) return;
            PhoneLooks.Review review = queue.review(offer);
            if (which == 0) {
                showLookPreview(offer.look, rows.findFocus());
            } else if (which == 2) {
                queue.discard(offer);
                feedback("Request discarded.");
            } else if (!review.rule.canSave()) {
                feedback(review.rule.description);
            } else {
                String sender = offer.from.name.replaceAll("[\\p{C}\\p{Zl}\\p{Zp}]", " ");
                confirm(review.action() + "?", "From " + sender + "\nLook  " + offer.look.name
                        + "\n\n" + review.rule.description, review.action(), () -> act(() -> {
                    if (service == null || service.phoneLooks() != queue) return;
                    queue.approve(review);
                    feedback("Look saved. Choose it under Looks or refresh your phone.");
                }));
            }
        });
    }

    private void phoneInstructions() {
        TextView msg = new TextView(this);
        msg.setTextColor(TEXT);
        msg.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh(.0215f));
        msg.setLineSpacing(0f, 1.25f);
        List<String> hosts = addresses();
        String fingerprint = service.certSha256();
        if (fingerprint.isEmpty()) { feedback(getString(R.string.phone_wait)); return; }
        String address = hosts.isEmpty() ? "" : "\n\n" + getString(R.string.address, hosts.get(0));
        msg.setText(getString(R.string.phone_help, service.settings().name())
                + address + "\n" + getString(R.string.fingerprint, TlsIdentity.grouped(fingerprint)));
        showStyledDialog(getString(R.string.connect_phone), false, msg, null, getString(R.string.close), false, true, null);
    }

    private void phoneCameras() {
        CameraProfiles store = service.cameraProfiles();
        List<Map<String,Object>> cameras = store.summaries();
        List<String> options = new ArrayList<>();
        for (Map<String,Object> row : cameras) options.add((String)row.get("name"));
        if (cameras.size() < CameraProfiles.LIMIT) options.add("Add camera");
        showStyledListDialog("Shared with household phones", options.toArray(new String[0]), null, -1, i -> {
            if (i == cameras.size()) {
                String id = "cam_" + java.util.UUID.randomUUID().toString().substring(0,8);
                edit("Camera name", "", false, name -> phoneCameraSource(id, name));
                return;
            }
            String id = (String)cameras.get(i).get("id"), name = options.get(i);
            showStyledListDialog(name, new String[]{"Replace source", "Remove camera"}, null, -1, pick -> {
                if (pick == 0) phoneCameraSource(id, name);
                else confirm("Remove " + name + "?", "Household phones will lose access to this camera.",
                        getString(R.string.remove), () -> act(() -> { store.remove(id); render(0); }));
            });
        });
    }

    private void phoneCameraSource(String id, String name) {
        String[] formats = {"url", "whep", "mjpeg", "snapshot"};
        showStyledListDialog("Camera source", new String[]{"RTSP or HTTP video", "WebRTC (WHEP)", "MJPEG", "Snapshot"},
                null, -1, i -> edit("Camera URL", "", true, url -> act(() -> {
                    service.cameraProfiles().put(id, Json.fields("name", name, formats[i], url.trim()));
                    render(0);
                    feedback("Camera shared with household phones");
                })));
    }

    private void updatePairing() {
        Auth auth = service.auth();
        String code = started ? auth.tvCode() : null, paired = auth.pairedName();
        // A TV-started code stays valid until it times out, also after leaving this screen (operator, D23).
        if (code != null) secureCode(true);
        String fingerprint = service.certSha256();
        String identity = fingerprint.isEmpty() ? "" : getString(R.string.fingerprint, TlsIdentity.grouped(fingerprint));
        String state = code != null ? getString(R.string.pair_code, code)
                : paired == null ? "" : getString(R.string.paired, paired);
        pairingStatus.setVisibility(state.isEmpty() ? View.GONE : View.VISIBLE);
        pairingFingerprint.setVisibility(identity.isEmpty() ? View.GONE : View.VISIBLE);
        if (!state.contentEquals(pairingStatus.getText())) pairingStatus.setText(state);
        if (!identity.contentEquals(pairingFingerprint.getText())) pairingFingerprint.setText(identity);
        if (code == null) secureCode(false);
    }
    private void secureCode(boolean secure) {
        int flag = WindowManager.LayoutParams.FLAG_SECURE;
        if (secure == ((getWindow().getAttributes().flags & flag) != 0)) return;
        if (secure) getWindow().addFlags(flag);
        else getWindow().clearFlags(flag);
    }

    private List<String> addresses() {
        List<String> result = new ArrayList<>();
        ConnectivityManager network = getSystemService(ConnectivityManager.class);
        LinkProperties link = network.getLinkProperties(network.getActiveNetwork());
        if (link != null) for (LinkAddress address : link.getLinkAddresses()) {
            String host = address.getAddress().getHostAddress();
            if (host.contains(":")) host = "[" + host + "]";
            result.add(host + ":" + service.settings().port());
        }
        return result;
    }

    private void refreshStatus() {
        List<String> clients = new ArrayList<>();
        for (Auth.Client c : service.auth().localClients()) clients.add(c.name);
        List<String> values = SettingsModel.statusRows(service.settingsStatus(), clients, addresses(), expanded());
        // Only the address group varies in length. Keep the other row views and their focus.
        if (statusViews.isEmpty()) {
            for (String value : values) statusViews.add(line(value));
        } else {
            while (statusViews.size() < values.size()) {
                TextView address = new TextView(this);
                styleText(address);
                styleRow(address);
                statusViews.add(1, address);
                rows.addView(address, statusStart + 1);
            }
            while (statusViews.size() > values.size()) {
                if (statusViews.get(1).hasFocus()) statusViews.get(2).requestFocus();
                rows.removeView(statusViews.remove(1));
            }
            for (int i = 0; i < values.size(); i++)
                if (!values.get(i).contentEquals(statusViews.get(i).getText())) statusViews.get(i).setText(values.get(i));
        }
        nextStatus = android.os.SystemClock.uptimeMillis() + 1000;
    }

    private String receivingText() {
        if ("Starting…".equals(receivingStatus)) return getString(R.string.starting);
        if ("Could not start".equals(receivingStatus)) return getString(R.string.start_error);
        return "Off".equals(receivingStatus) ? getString(R.string.off) : receivingStatus;
    }

    private void setup() {
        boolean overlay = android.provider.Settings.canDrawOverlays(this);
        boolean exempt = getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(getPackageName());
        Uri pkg = Uri.parse("package:" + getPackageName());
        Intent plain = new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION);
        Intent specific = new Intent(plain).setData(pkg);
        Intent details = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg);
        Intent battery = new Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
        boolean fireTv = isFireTv();
        Setup.Target target = Setup.overlayTarget(fireTv, resolves(specific), resolves(plain), resolves(details));
        Intent overlayIntent = target == Setup.Target.PACKAGE_OVERLAY ? specific
                : target == Setup.Target.OVERLAY ? plain : target == Setup.Target.APP_DETAILS ? details : null;

        if (receiving && service != null && "On".equals(receivingStatus) && shownConflict == 0) {
            List<String> hosts = addresses();
            LinearLayout statusCard = new LinearLayout(this);
            statusCard.setOrientation(LinearLayout.VERTICAL);
            statusCard.setBackground(cardBox(0xff142820, 0xff111d1a, 0x6666bb6a, .016f));
            statusCard.setPadding(sh(.024f), sh(.018f), sh(.024f), sh(.018f));
            LinearLayout topRow = new LinearLayout(this);
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(Gravity.CENTER_VERTICAL);
            View liveDot = new View(this);
            GradientDrawable ldb = new GradientDrawable();
            ldb.setShape(GradientDrawable.OVAL);
            ldb.setColor(GREEN);
            liveDot.setBackground(ldb);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(sh(.013f), sh(.013f));
            dlp.rightMargin = sh(.012f);
            topRow.addView(liveDot, dlp);
            if (hosts.isEmpty()) {
                heading(topRow, getString(R.string.waiting_network), .024f, TEXT, true);
                statusCard.addView(topRow);
                heading(statusCard, getString(R.string.connect_network), .019f, MUTED, false)
                        .setPadding(0, sh(.006f), 0, 0);
            } else {
                String address = hosts.get(0);
                for (String host : hosts) if (!host.startsWith("[")) { address = host; break; }
                heading(topRow, getString(R.string.listening, address), .024f, TEXT, true);
                statusCard.addView(topRow);
                heading(statusCard, overlay
                        ? getString(R.string.add_ha)
                        : fireTv
                        ? getString(R.string.add_fire)
                        : getString(R.string.allow_codes),
                        .019f, MUTED, false).setPadding(0, sh(.006f), 0, 0);
            }
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-1, -2);
            clp.bottomMargin = sh(.010f);
            rows.addView(statusCard, clp);
        }

        permissionRow(getString(R.string.overlay_step), overlay, overlayIntent, false,
                getString(fireTv ? R.string.fire_adb : R.string.overlay_adb, Setup.OVERLAY_COMMAND));

        String testStatus = getString(overlay ? R.string.ready : R.string.need_overlay);
        LinearLayout testRow = valueRow(getString(R.string.test_step), testStatus, null);
        replaceValue(testRow, statusPill(testStatus, overlay ? 0xff7fd0fa : AMBER,
                overlay ? 0x243ba3e0 : AMBER_BG, overlay ? 0x553ba3e0 : 0x55ffb74d));
        bindLeftToRail(testRow);
        testRow.setOnClickListener(v -> act(() -> {
            if (!android.provider.Settings.canDrawOverlays(this)) { feedback(getString(R.string.need_overlay)); return; }
            if (testCard != null) testCard.dismiss();
            testCard = TestCard.show(this);
        }));

        if (receivingStatus != null && !"On".equals(receivingStatus) && !"Off".equals(receivingStatus))
            line(receivingText());
        if (resumedOnOpen && receiving && service != null) line(getString(R.string.resumed));
        if (!receiving || (service == null && !HeraldService.startPending)) {
            LinearLayout startBtn = accentCtaButton(rows, "mdi:rocket-launch", getString(R.string.start_step), false, () -> {
                Runnable start = () -> {
                    HeraldService.requestStart(this, HeraldService.receiving(this), "setup");
                    refreshSetup();
                };
                if (android.provider.Settings.canDrawOverlays(this)) start.run();
                else confirm(getString(R.string.start_title), getString(R.string.start_warning), getString(R.string.start), start);
            });
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-1, sh(.058f));
            slp.topMargin = sh(.010f);
            startBtn.setLayoutParams(slp);
            bindLeftToRail(startBtn);
        }
        if (receiving && service != null && shownConflict != 0) {
            line(getString(R.string.port_conflict, Integer.toString(shownConflict)));
            int next = shownSuggestion;
            if (next != 0) action(getString(R.string.use_port, Integer.toString(next)), () -> {
                service.changeSettings(Json.fields("device", Json.fields("port", next)));
                refreshSetup();
            });
            else line(getString(R.string.another_port));
        }
        if (receiving) {
            Button stopBtn = action(getString(R.string.stop), () -> {
                getSharedPreferences("herald", MODE_PRIVATE).edit().putBoolean("receiving", false).remove("start_error").commit();
                HeraldService.startRefused = false;
                HeraldService.startPending = false;
                Watchdog.cancel(this);
                if (HeraldService.instance() != null) startService(new Intent(this, HeraldService.class).setAction(HeraldService.STOP));
                refreshSetup();
            });
            stopBtn.setTextColor(0xffef9a9a);
        }
        if (receiving && service != null && service.tvStateSupported()) {
            Map<String, Object> access = service.tvAccessStatus();
            trackingRow(access, false);
            trackingRow(access, true);
        }
        privacyRow();
        if (moreOptions()) permissionRow(getString(R.string.battery), exempt,
                Setup.batteryTarget(fireTv, resolves(battery)) == Setup.Target.BATTERY ? battery : null,
                true, getString(R.string.battery_adb, fireTv ? "Fire TV" : getString(R.string.this_tv), Setup.BATTERY_COMMAND));
    }

    private void trackingRow(Map<String, Object> access, boolean playback) {
        String status = Setup.trackingStatus(access, playback);
        if (status == null) return;
        switch (status) {
            case "Allowed": status = getString(R.string.allowed); break;
            case "Allowed · waiting": status = getString(R.string.waiting); break;
            case "Connected": status = getString(R.string.connected); break;
            case "Off": status = getString(R.string.off); break;
            case "Check access": status = getString(R.string.check_access); break;
        }
        if (playback) setupListenerConnected = Boolean.TRUE.equals(access.get("notification_listener_connected"));
        String title = playback ? getString(R.string.playing) : getString(R.string.current_app);
        String permission = playback ? getString(R.string.notifications) : getString(R.string.usage);
        LinearLayout row = valueRow(title, status, getString(R.string.optional_ha, permission));
        bindLeftToRail(row);
        row.setOnClickListener(v -> confirm(permission,
                getString(playback ? R.string.tracking_playback : R.string.tracking_app),
                getString(R.string.settings), () -> openTrackingSettings(playback, permission)));
    }

    private void openTrackingSettings(boolean playback, String permission) {
        Intent intent = new Intent(playback ? android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS
                : android.provider.Settings.ACTION_USAGE_ACCESS_SETTINGS);
        try {
            startActivity(intent);
        } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
            TextView msg = new TextView(this);
            msg.setText("This TV didn't open the shortcut. Look for " + permission
                    + " under Special app access in TV settings and select Herald. "
                    + "If it's missing, see the TV state guide in the Home Assistant docs for Herald.");
            msg.setTextColor(MUTED);
            msg.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh(.021f));
            showStyledDialog(permission, false, msg, null, getString(R.string.close), false, true, null);
        }
    }

    private void refreshSetup() {
        main.removeCallbacks(poll);
        poll.run();
    }

    private boolean resolves(Intent intent) { return intent.resolveActivity(getPackageManager()) != null; }

    private boolean isFireTv() {
        return Setup.isFireTv(getPackageManager().hasSystemFeature("amazon.hardware.fire_tv"), Build.MANUFACTURER, Build.MODEL);
    }

    private void permissionRow(String label, boolean granted, Intent intent, boolean batteryRow, String fallback) {
        String status = getString(batteryRow ? (granted ? R.string.exempt : R.string.not_exempt)
                : (granted ? R.string.allowed : R.string.missing));
        LinearLayout row = valueRow(label, status, null);
        replaceValue(row, statusPill(status, granted ? GREEN : AMBER, granted ? GREEN_BG : AMBER_BG,
                granted ? 0x5566bb6a : 0x55ffb74d));
        bindLeftToRail(row);
        row.setOnClickListener(v -> {
            if (intent != null) {
                try { startActivity(intent); return; }
                // Fire OS guards some Settings screens with a signature permission: SecurityException even when they resolve.
                catch (android.content.ActivityNotFoundException | SecurityException unavailable) { /* Show the ADB instructions. */ }
            }
            LinearLayout labels = (LinearLayout) row.getChildAt(0);
            if (labels.getChildCount() == 1) {
                TextView adb = heading(labels, fallback, .0175f, MUTED, false);
                adb.setPadding(0, sh(.004f), 0, 0);
                row.requestLayout();
            }
        });
    }

    /** Opens an app's page in Google Play, without a permission or package query; {@code noStore} is shown when Play cannot open. */
    private void openPlayListing(String packageName, int noStore) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + packageName))
                    .setPackage("com.android.vending"));
        } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
            feedback(getString(noStore));
        }
    }

    private void monitorShortcut() {
        // The Remote shortcut edition's MonitorShortcut, or the Herald Remote Keys add-on (PLAN-20261215-remote-keys-addon T03).
        String provider = RemoteShortcutHost.provider(this);
        if (provider == null) {
            if ("play".equals(HeraldService.detectEdition(this))) {
                line(getString(R.string.remote_keys_need));
                action(getString(R.string.remote_keys_play),
                        () -> openPlayListing(RemoteBridgeContract.ADDON_PACKAGE, R.string.remote_keys_no_store));
            } else {
                line("To test or assign remote buttons, install the Herald Remote Keys add-on or the Remote shortcut APK. See About → Update Herald.");
            }
            line("You can also open the HUD or parked cameras without extra permissions using a remote mapper such as tvQuickActions, Button Mapper or Projectivy.");
            return;
        }
        boolean authorized = RemoteShortcutHost.available(this);
        int selected = authorized ? RemoteShortcutHost.mode(this) : 0;
        String label = !authorized ? ("addon".equals(provider) ? "Turn on Herald Remote Keys" : "Accessibility required")
                : RemoteShortcutHost.supported(this, selected)
                ? RemoteShortcutHost.MODES[selected] : "Unavailable · use Home Assistant";
        boolean hud = RemoteShortcutHost.targetsHud(this);
        LinearLayout targetRow = valueRow("Shortcut opens", hud ? "HUD" : "Parked monitor", null);
        bindLeftToRail(targetRow);
        targetRow.setOnClickListener(v -> act(() -> {
            RemoteShortcutHost.targetHud(this, !hud);
            render(rows.indexOfChild(rows.getFocusedChild()));
        }));
        LinearLayout keyRow = valueRow("Remote shortcut", label, null);
        bindLeftToRail(keyRow);
        keyRow.setOnClickListener(v -> act(() -> {
            if (!RemoteShortcutHost.available(this)) {
                turnOnShortcut(provider);
                return;
            }
            java.util.List<Integer> modes = new java.util.ArrayList<>();
            java.util.List<String> labels = new java.util.ArrayList<>();
            for (int i = 0; i < RemoteShortcutHost.MODES.length; i++) if (RemoteShortcutHost.supported(this, i)) {
                modes.add(i);
                labels.add(RemoteShortcutHost.MODES[i]);
            }
            showStyledListDialog(hud ? "Open HUD" : "Focus a parked monitor",
                    labels.toArray(new String[0]), null, modes.indexOf(selected), item -> {
                        int mode = modes.get(item);
                        HeraldService herald = service;
                        HeraldService.RemoteKeySet seen = herald == null ? null : herald.remoteKeySet();
                        List<RemoteKeys.Mapping> learned = seen == null ? new ArrayList<>() : seen.keys;
                        // Herald Free has one remote shortcut: a classic mode or a learned key (remote key triggers T03).
                        if (mode != 0 && !learned.isEmpty() && !activeEntitlements().isPro()) {
                            int expectedRevision = seen.revision;
                            confirm("Use " + RemoteShortcutHost.MODES[mode] + " instead of " + learned.get(0).name + "?",
                                    "Free supports one shortcut. This removes your learned keys. Pro lets you keep both.",
                                    "Yes", () -> act(() -> {
                                        // One step, bound to the keys this dialog showed (ShortcutSwap): the keys
                                        // stay unless the provider still runs the mode and nothing changed them.
                                        try {
                                            herald.replaceRemoteKeysWithShortcut(expectedRevision, mode);
                                        } catch (Api.Failure refused) {
                                            if (refused.status != 409) throw refused;
                                            feedback(ShortcutSwap.REVISION_CHANGED.equals(refused.getMessage())
                                                    ? "Your remote keys changed meanwhile. Nothing was removed."
                                                    : shortcutName(provider) + " is disconnected. Nothing was removed.");
                                        }
                                        rerender();
                                    }));
                            return;
                        }
                        RemoteShortcutHost.select(this, mode);
                        rerender();
                    });
        }));
        remoteKeysRow();
        shownPause = RemoteShortcutHost.paused(this);
        LinearLayout pause = valueRow("Pause remote shortcuts", shownPause ? "On" : "Off",
                "Let buttons work normally. Your shortcuts stay saved.");
        bindLeftToRail(pause);
        pause.setOnClickListener(v -> act(() -> {
            RemoteShortcutHost.setPaused(this, !RemoteShortcutHost.paused(this));
            rerender();
        }));
        if ("addon".equals(provider) && RemoteShortcutHost.builtinDeclared(this)) {
            LinearLayout move = valueRow(getString(R.string.remote_keys_move), "", getString(R.string.remote_keys_move_help));
            bindLeftToRail(move);
            move.setOnClickListener(v -> askForAccessibility());
        }
        shortcutStatus = note("");
        updateShortcutStatus();
    }

    private void updateShortcutStatus() {
        nextShortcutStatus = android.os.SystemClock.uptimeMillis() + 2000;
        Map<String, Object> state = RemoteShortcutHost.status(this);
        if (state == null) {
            shortcutStatus.setText("Remote shortcuts unavailable");
            return;
        }
        String reason;
        switch (String.valueOf(state.get("filter_reason"))) {
            case "paused": reason = "paused"; break;
            case "disconnected": reason = "disconnected"; break;
            case "capture": reason = "waiting for a button"; break;
            case "shortcut": reason = "shortcut ready"; break;
            case "learned_keys": reason = "learned keys"; break;
            case "shortcut_and_keys": reason = "shortcut and learned keys"; break;
            case "finishing_press": reason = "waiting for release"; break;
            case "idle": reason = "idle"; break;
            default: reason = "reason unavailable";
        }
        String text = ("addon".equals(state.get("provider")) ? "Remote Keys add-on" : "Built-in")
                + (Boolean.TRUE.equals(state.get("enabled")) ? " · Accessibility on" : " · Accessibility off")
                + (Boolean.TRUE.equals(state.get("bound")) ? " · connected" : " · disconnected")
                + "\nFiltering " + (Boolean.TRUE.equals(state.get("filtering")) ? "on" : "off")
                + " (" + reason + ") · " + state.get("active") + " of " + state.get("keys") + " learned keys active";
        if (!text.contentEquals(shortcutStatus.getText())) shortcutStatus.setText(text);
    }

    private void rerender() { render(rows.indexOfChild(rows.getFocusedChild())); }

    private static String shortcutName(String provider) {
        return "addon".equals(provider) ? "Herald Remote Keys" : "Remote shortcut";
    }

    /**
     * The shortcut is off. The add-on asks for Accessibility in its own setup screen; only the
     * built-in shortcut uses Herald's disclosure dialog.
     */
    private void turnOnShortcut(String provider) {
        if ("addon".equals(provider)) openRemoteKeysSetup();
        else if ("builtin".equals(provider)) askForAccessibility();
        else feedback("Remote keys aren’t available on this TV.");
    }

    private void openRemoteKeysSetup() {
        try {
            startActivity(new Intent().setComponent(new ComponentName(RemoteBridgeContract.ADDON_PACKAGE,
                    RemoteBridgeContract.ADDON_SETUP_ACTIVITY)));
        } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
            feedback("Open Herald Remote Keys from your apps to turn it on.");
        }
    }

    private void askForAccessibility() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFocusable(false);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        TextView intro = heading(body,
                getString(R.string.access_intro),
                .0205f, TEXT, true);
        intro.setLineSpacing(0f, 1.25f);

        TextView doesHead = heading(body, getString(R.string.access_does), .0195f, BLUE, true);
        doesHead.setPadding(0, sh(.014f), 0, sh(.003f));
        TextView doesBody = heading(body,
                getString(R.string.access_explain),
                .0185f, MUTED, false);
        doesBody.setLineSpacing(0f, 1.25f);

        TextView notHead = heading(body, getString(R.string.access_limits), .0195f, BLUE, true);
        notHead.setPadding(0, sh(.014f), 0, sh(.003f));
        TextView notBody = heading(body,
                getString(R.string.access_never),
                .0185f, MUTED, false);
        notBody.setLineSpacing(0f, 1.25f);

        TextView sharesHead = heading(body, getString(R.string.access_share), .0195f, BLUE, true);
        sharesHead.setPadding(0, sh(.014f), 0, sh(.003f));
        TextView sharesBody = heading(body,
                getString(R.string.access_data),
                .0185f, MUTED, false);
        sharesBody.setLineSpacing(0f, 1.25f);

        TextView opt = heading(body,
                getString(R.string.access_optional),
                .0185f, MUTED, false);
        opt.setLineSpacing(0f, 1.25f);
        opt.setPadding(0, sh(.014f), 0, 0);

        scroll.addView(body, new ScrollView.LayoutParams(-1, -2));
        showStyledDialog(getString(R.string.access_title), false, scroll,
                getString(R.string.decline), getString(R.string.accept), false, false, () -> {
                    MonitorShortcut.recordConsent(this);
                    if (MonitorShortcut.available()) { // Turned on before anyone agreed: it works from now on.
                        rerender();
                        return;
                    }
                    try { startActivity(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)); }
                    catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
                        feedback(isFireTv() ? getString(R.string.fire_block)
                                : getString(R.string.open_access));
                    }
                });
    }

    // ---- Remote keys (PLAN-20261209-remote-key-triggers T03) ----

    private void remoteKeysRow() {
        int count = service == null ? 0 : service.storedRemoteKeys().size();
        LinearLayout row = valueRow("Remote keys", count == 0 ? "None" : count == 1 ? "1 key" : count + " keys", null);
        bindLeftToRail(row);
        row.setOnClickListener(v -> act(this::remoteKeysList));
    }

    private void remoteKeysList() {
        HeraldService herald = service;
        if (herald == null) {
            feedback("Start receiving to set up remote keys.");
            return;
        }
        List<RemoteKeys.Mapping> keys = herald.storedRemoteKeys();
        String[] labels = new String[keys.size() + 2];
        boolean[] proFlags = new boolean[labels.length];
        labels[0] = "Add key";
        labels[1] = "Test a button";
        proFlags[0] = !keys.isEmpty() && !activeEntitlements().isPro();
        Map<String, Map<String, String>> named = herald.storedRemoteKeyLabels();
        for (int i = 0; i < keys.size(); i++) labels[i + 2] = keys.get(i).name + " · " + remoteKeySummary(keys.get(i), named);
        showStyledListDialog("Remote keys", labels, proFlags, 0, item -> {
            if (item == 0 && RemoteShortcutHost.paused(this)) {
                feedback(RemoteKeys.RESUME_HINT);
                return;
            }
            if (item == 0) addRemoteKey();
            else if (item == 1) testRemoteButton(herald);
            else remoteKeyEditor(keys.get(item - 2).id, null);
        });
    }

    private void testRemoteButton(HeraldService herald) {
        // Test again comes directly from the result dialog, bypassing the Remote keys menu.
        if (RemoteShortcutHost.paused(this)) {
            feedback(RemoteKeys.RESUME_HINT);
            return;
        }
        // Stay out of the permission and editing flows, even with a full Free mapping list.
        String provider = RemoteShortcutHost.provider(this);
        if (!RemoteShortcutHost.available(this)) {
            if ("addon".equals(provider)) openRemoteKeysSetup();
            else feedback("Turn on Remote shortcut in Android Accessibility to test a button.");
            return;
        }
        java.util.concurrent.CompletableFuture<Map<String, Object>> capture;
        try {
            capture = RemoteShortcutHost.beginCapture(this, true);
        } catch (Api.Failure error) {
            feedback(RemoteKeys.testStartError(error.getMessage(), shortcutName(provider)));
            return;
        }
        TextView message = keyTestMessage("Press a spare button within 20 seconds. "
                + "Press OK or Back to cancel. Nothing is saved.");
        Dialog wait = showStyledDialog("Test a button", false, message, getString(R.string.cancel), null, false, false, null);
        keyTest = wait;
        Runnable timeout = () -> capture.complete(null);
        wait.setOnDismissListener(dialog -> {
            main.removeCallbacks(timeout);
            capture.cancel(false);
            if (keyTest == wait) keyTest = null;
        });
        main.postDelayed(timeout, 20000);
        capture.whenComplete((result, error) -> main.post(() -> {
            if (keyTest != wait || !wait.isShowing() || !started || isFinishing() || isDestroyed()) return;
            wait.dismiss();
            String summary;
            if (error != null && RemoteKeys.PAUSED.equals(RemoteKeys.captureReason(error)))
                summary = "The test stopped because remote shortcuts were paused.";
            else if (error != null) summary = "addon".equals(provider) ? "Herald Remote Keys disconnected. Open it to check."
                    : "Remote shortcut disconnected. Check Android Accessibility.";
            else if (result == null) summary = "Herald didn’t detect a supported button. Try another. "
                    + "Some buttons go directly to the TV or soundbar.";
            else summary = RemoteKeys.testResult(herald.storedRemoteKeys(),
                    ((Number) result.get("key_code")).intValue(), (String) result.get("device"),
                    (String) result.get("key_name"));
            Dialog done = showStyledDialog("Button test", false, keyTestMessage(summary),
                    "Done", "Test again", false, false, () -> testRemoteButton(herald));
            keyTest = done;
            done.setOnDismissListener(dialog -> {
                if (keyTest == done) keyTest = null;
            });
        }));
    }

    private TextView keyTestMessage(String text) {
        TextView message = new TextView(this);
        message.setText(text);
        message.setTextColor(MUTED);
        message.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh(.0215f));
        message.setLineSpacing(0f, 1.28f);
        return message;
    }

    private static String remoteActionLabel(String action) {
        switch (action) {
            case "hud": return "Open HUD";
            case "monitor": return "Focus monitor";
            case "event": return "Home Assistant";
            default: return "None";
        }
    }

    /** The action's name, or what Home Assistant runs for this gesture when it has said so. */
    private static String remoteActionLabel(String action, String id, String gesture,
                                            Map<String, Map<String, String>> named) {
        String label = action.equals("event") ? RemoteKeyLabels.of(named, id, gesture) : null;
        return label == null ? remoteActionLabel(action) : label;
    }

    private static String remoteKeySummary(RemoteKeys.Mapping m, Map<String, Map<String, String>> named) {
        List<String> parts = new ArrayList<>();
        if (!m.press.equals("none")) parts.add("Press: " + RemoteKeyLabels.shorten(remoteActionLabel(m.press, m.id, "press", named)));
        if (!m.hold.equals("none")) parts.add("Hold: " + RemoteKeyLabels.shorten(remoteActionLabel(m.hold, m.id, "hold", named)));
        if (!m.dbl.equals("none")) parts.add("Double: " + RemoteKeyLabels.shorten(remoteActionLabel(m.dbl, m.id, "double", named)));
        return String.join(", ", parts);
    }

    private void addRemoteKey() {
        HeraldService herald = service;
        if (herald == null) {
            feedback("Start receiving to set up remote keys.");
            return;
        }
        List<RemoteKeys.Mapping> keys = herald.storedRemoteKeys();
        // A second key is Pro: say so before waiting for a button (402 opens the upgrade prompt in act).
        if (!keys.isEmpty()) activeEntitlements().requirePro("remote key triggers");
        if (keys.size() >= RemoteKeys.MAX_KEYS) {
            feedback("Herald keeps up to " + RemoteKeys.MAX_KEYS + " remote keys.");
            return;
        }
        if (!RemoteShortcutHost.available(this)) {
            turnOnShortcut(RemoteShortcutHost.provider(this));
            return;
        }
        confirm("Add a remote key", "Press the button you want to use within 20 seconds.", getString(R.string.start), () -> {
            Thread learn = new Thread(() -> {
                Map<String, Object> learned = null;
                Api.Failure failed = null;
                try { learned = herald.learnRemoteKey(20); }
                catch (Api.Failure e) { failed = e; }
                Map<String, Object> result = learned;
                Api.Failure failure = failed;
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) act(() -> learnedRemoteKey(herald, result, failure));
                });
            }, "herald-learn-key");
            learn.setDaemon(true);
            learn.start();
        });
    }

    private void learnedRemoteKey(HeraldService herald, Map<String, Object> learned, Api.Failure failure) {
        if (failure != null) {
            if (failure.status == 408) {
                feedback("No button detected. Some buttons go straight to the TV or soundbar.");
                return;
            }
            if (failure.status == 409 && RemoteKeys.PAUSED.equals(failure.getMessage())) {
                feedback(RemoteKeys.RESUME_HINT);
                return;
            }
            if (failure.status == 409 && "shortcut off".equals(failure.getMessage())) {
                turnOnShortcut(RemoteShortcutHost.provider(this));
                return;
            }
            if (failure.status == 409 && "learning".equals(failure.getMessage())) {
                feedback("Herald is already waiting for a button. Try again in a moment.");
                return;
            }
            throw failure;
        }
        if (herald == null || service != herald) throw new Api.Failure(503, "Start receiving to set up remote keys.");
        int code = ((Number) learned.get("key_code")).intValue();
        String device = (String) learned.get("device");
        ShortcutSwap.Edit seen = new ShortcutSwap.Edit(herald::remoteKeySet);
        List<RemoteKeys.Mapping> keys = seen.keys;
        // The mapping this button already runs, if any; one bound to another remote leaves it free here.
        RemoteKeys.Mapping same = RemoteKeys.match(keys, code, device);
        if (same != null) {
            feedback(same.name + " already uses this button.");
            remoteKeyEditor(same.id, device);
            return;
        }
        Set<String> taken = new HashSet<>();
        for (RemoteKeys.Mapping m : keys) taken.add(m.id);
        String name = (String) learned.get("key_name");
        String id = RemoteKeys.newId(name, taken);
        boolean pro = activeEntitlements().isPro();
        Map<String, Object> key = new LinkedHashMap<>();
        key.put("id", id);
        key.put("name", name);
        key.put("key_code", code);
        key.put("device", null);
        key.put("device_name", learned.get("device_name"));
        key.put("press", pro ? "event" : "hud");
        key.put("hold", "none");
        key.put("double", "none");
        key.put("keep_normal", false);
        int classic = RemoteShortcutHost.mode(this);
        putRemoteKeyList(herald, seen.add(key));
        // Saving a Free key turns the classic mode off (HeraldService.putRemoteKeys); say so.
        if (!pro && classic != 0 && RemoteShortcutHost.mode(this) == 0)
            feedback(RemoteShortcutHost.MODES[classic] + " is off now. Herald Free has one remote shortcut.");
        rerender();
        remoteKeyEditor(id, device);
    }

    private static RemoteKeys.Mapping remoteKey(List<RemoteKeys.Mapping> keys, String id) {
        for (RemoteKeys.Mapping m : keys) if (m.id.equals(id)) return m;
        return null;
    }

    /** One learned key: Press, Hold and Double actions, the normal action, Only this remote, Remove. */
    private void remoteKeyEditor(String id, String learnedDevice) {
        HeraldService herald = service;
        ShortcutSwap.Edit seen = herald == null ? null : new ShortcutSwap.Edit(herald::remoteKeySet);
        RemoteKeys.Mapping m = seen == null ? null : remoteKey(seen.keys, id);
        if (m == null) return;
        ScrollView scroll = new ScrollView(this);
        scroll.setFocusable(false);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setClipChildren(false);
        list.setPadding(sh(.004f), sh(.004f), sh(.004f), sh(.004f));
        scroll.addView(list);
        Dialog[] holder = new Dialog[1];
        String[][] gestures = {{"press", "Press", m.press}, {"hold", "Hold", m.hold}, {"double", "Double press", m.dbl}};
        View first = null;
        for (String[] g : gestures) {
            String label = g[2].equals("event") ? RemoteKeyLabels.of(herald.storedRemoteKeyLabels(), id, g[0]) : null;
            View row = editorRow(list, holder, g[1],
                    label == null ? remoteActionLabel(g[2]) : remoteActionLabel(g[2]) + ": " + label,
                    () -> pickRemoteKeyAction(herald, seen, id, learnedDevice, g[0], g[1], g[2]));
            if (first == null) first = row;
        }
        editorRow(list, holder, "Also do the normal action", m.keepNormal ? "On" : "Off", () -> {
            changeRemoteKey(herald, seen, id, key -> key.put("keep_normal", !m.keepNormal));
            remoteKeyEditor(id, learnedDevice);
        });
        String device = m.device != null ? m.device : learnedDevice;
        if (device != null) {
            editorRow(list, holder, "Only this remote", m.device != null ? "On" : "Off", () -> {
                changeRemoteKey(herald, seen, id, key -> key.put("device", m.device != null ? null : device));
                remoteKeyEditor(id, device);
            });
        }
        editorRow(list, holder, getString(R.string.remove), null, () -> {
            putRemoteKeyList(herald, seen.remove(id));
            rerender();
            feedback(m.name + " removed.");
        });
        boolean replays = m.keyCode == KeyEvent.KEYCODE_BACK || m.keyCode == KeyEvent.KEYCODE_DPAD_CENTER;
        if (m.press.equals("none") && !m.keepNormal && !replays) {
            TextView help = new TextView(this);
            help.setText("A short press of this button will do nothing.");
            help.setTextColor(MUTED);
            help.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh(.0185f));
            help.setPadding(sh(.004f), sh(.012f), sh(.004f), 0);
            list.addView(help);
        }
        holder[0] = showStyledDialog(m.deviceName == null ? m.name : m.name + " · " + m.deviceName, false, scroll,
                "Done", null, false, false, null);
        first.post(first::requestFocus);
    }

    private View editorRow(LinearLayout list, Dialog[] holder, String title, String value, Runnable pick) {
        LinearLayout row = new LinearLayout(this) {
            @Override public CharSequence getAccessibilityClassName() { return Button.class.getName(); }
        };
        styleRow(row);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = new TextView(this);
        styleText(name);
        name.setText(title);
        row.addView(name, new LinearLayout.LayoutParams(0, -2, 1f));
        if (value != null) {
            TextView current = new TextView(this);
            styleText(current);
            current.setText(value);
            current.setTextColor(0xffb5d8eb);
            current.setPadding(sh(.02f), 0, 0, 0);
            // A long Home Assistant label is cut before it can push the row's name out.
            current.setMaxWidth(sh(.56f));
            row.addView(current, new LinearLayout.LayoutParams(-2, -2));
        }
        row.setContentDescription(value == null ? title : title + ", " + value);
        row.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
            act(pick);
        });
        list.addView(row);
        return row;
    }

    private void pickRemoteKeyAction(HeraldService herald, ShortcutSwap.Edit seen, String id,
            String learnedDevice, String gesture, String title, String current) {
        String[] values = RemoteKeys.ACTIONS.toArray(new String[0]);
        String[] labels = new String[values.length];
        boolean[] proFlags = new boolean[values.length];
        boolean pro = activeEntitlements().isPro();
        for (int i = 0; i < values.length; i++) {
            labels[i] = remoteActionLabel(values[i]);
            proFlags[i] = !pro && values[i].equals("event");
        }
        showStyledListDialog(title, labels, proFlags, RemoteKeys.ACTIONS.indexOf(current), item -> {
            changeRemoteKey(herald, seen, id, key -> RemoteKeys.pick(key, gesture, values[item], pro, seen.keys));
            remoteKeyEditor(id, learnedDevice);
        });
    }

    private void changeRemoteKey(HeraldService herald, ShortcutSwap.Edit seen, String id,
            Consumer<Map<String, Object>> change) {
        if (herald == null || service != herald) throw new Api.Failure(503, "Start receiving to set up remote keys.");
        putRemoteKeyList(herald, seen.change(id, change));
        rerender();
    }

    /** Saves the whole list through the same path as PUT /v1/remote_keys; failures reach act(). */
    private void putRemoteKeyList(HeraldService herald, Map<String, Object> body) {
        if (herald == null || service != herald) throw new Api.Failure(503, "Start receiving to set up remote keys.");
        try {
            herald.putRemoteKeys(body);
        } catch (Api.Failure e) {
            if (e.status == 409 && ShortcutSwap.REVISION_CHANGED.equals(e.getMessage())) {
                rerender();
                throw new Api.Failure(409, "Your remote keys changed meanwhile. Try again.");
            }
            throw e;
        } catch (RemoteKeys.Invalid e) {
            throw new Api.Failure(400, e.field.endsWith(".press") ? "Pick an action for Press, Hold or Double press."
                    : "keys".equals(e.field) ? "That button is already set up." : "Check this remote key.");
        }
    }

    private UsageReporter activeUsageReporter() {
        if (service != null && service.usage != null) return service.usage;
        return UsageReporter.open(getFilesDir());
    }

    private void privacyRow() {
        action(getString(R.string.privacy), () -> {
            TextView msg = new TextView(this);
            String privacy = getString(R.string.privacy_text);
            if (service != null && service.awayVisible()) {
                privacy = privacy + "\n\n" + getString(R.string.privacy_away_text);
            }
            msg.setText(privacy);
            msg.setTextColor(MUTED);
            msg.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh(.021f));
            msg.setLineSpacing(0f, 1.3f);
            ScrollView scroll = new ScrollView(this);
            scroll.addView(msg);
            showStyledDialog(getString(R.string.privacy), false, scroll, null, getString(R.string.close), false, true, null);
        });
        UsageReporter ur = activeUsageReporter();
        boolean on = ur.isEnabled();
        action(getString(on ? R.string.usage_stats_on : R.string.usage_stats_off), () -> {
            UsageReporter.Snapshot snap = service != null ? service.usageSnapshot() : null;
            boolean next = !ur.isEnabled();
            if (ur.setEnabled(next, snap, System.currentTimeMillis() / 1000L)) {
                feedback(getString(next ? R.string.usage_stats_enabled : R.string.usage_stats_disabled));
            } else {
                feedback("Could not save that setting. Check TV storage and try again.");
            }
            render(0);
        });
    }

    private Entitlements activeEntitlements() {
        if (service != null && service.entitlements() != null) {
            return service.entitlements();
        }
        if (fallbackEntitlements == null) {
            fallbackEntitlements = new Entitlements(new java.io.File(getFilesDir(), "license.token"), null, settingsPolicy);
        }
        return fallbackEntitlements;
    }

    private String activeDeviceId() {
        if (service != null && service.deviceId() != null) return service.deviceId();
        return getSharedPreferences("herald", MODE_PRIVATE).getString("device_id", "");
    }

    private void stopProPoll() {
        proSessionGen++;
        proBusy = false;
        proCode = null;
        proPollToken = null;
        proUrl = null;
        proError = null;
        proConsecutiveErrors = 0;
        proDeadlineElapsedMs = 0L;
    }

    private String demoLabel(SettingsModel.DemoRoom room, int tile) {
        switch (tile) {
            case 0: return getString(R.string.demo_light, room.brightness());
            case 1: return getString(room.atDriveway() ? R.string.demo_drive : R.string.demo_porch);
            case 2: return getString(room.fanOn() ? R.string.demo_fan_on : R.string.demo_fan_off);
            default:
                String scene = getString(room.movieOn() ? R.string.demo_lights : R.string.demo_movie);
                return getString(room.usesKeys() ? R.string.demo_key : R.string.demo_scene, scene);
        }
    }

    private void demoRoom() {
        SettingsModel.DemoRoom room = new SettingsModel.DemoRoom(HeraldService.detectEdition(this),
                RemoteShortcutHost.supportedByBuildOrAddon(this));
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        heading(body, getString(R.string.demo_help),
                .020f, MUTED, false).setPadding(0, 0, 0, sh(.015f));
        Button[] tiles = new Button[4];
        for (int row = 0; row < 2; row++) {
            LinearLayout pair = new LinearLayout(this);
            body.addView(pair, new LinearLayout.LayoutParams(-1, -2));
            for (int column = 0; column < 2; column++) {
                final int tile = row * 2 + column;
                Button b = tiles[tile] = button(pair, demoLabel(room, tile));
                b.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh(.021f));
                b.setGravity(Gravity.CENTER);
                b.setPadding(0, 0, 0, 0);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, sh(.079f), 1);
                lp.setMargins(sh(.004f), sh(.004f), sh(.004f), sh(.004f));
                b.setLayoutParams(lp);
                b.setOnClickListener(v -> {
                    room.press(tile);
                    for (int i = 0; i < tiles.length; i++) tiles[i].setText(demoLabel(room, i));
                });
            }
        }
        Dialog dialog = showStyledDialog(getString(R.string.demo_title), true, body,
                getString(R.string.close_preview), null, false, false, null);
        tiles[0].requestFocus();
        watchPreview(dialog);
    }

    /**
     * Opens the Herald Pro page and asks for an activation code at once. {@code screen} is the
     * ProClient.SCREEN word for where the person asked. The Google Play edition has no code and
     * sends nothing: there the page just opens.
     */
    private void openHeraldProSection(String screen) {
        int proTab = SettingsModel.SECTIONS.indexOf("Herald Pro");
        if (proTab < 0) return;
        pickingLook = false;
        category = null;
        editingLook = null;
        section = proTab;
        if (contentScroll != null) contentScroll.scrollTo(0, 0);
        if (!Entitlements.isPlayBuild()) {
            startProActivation(screen, false);
        } else {
            render(0);
        }
    }

    private SettingsModel.ProShowcaseItem showcaseCopy(SettingsModel.ProShowcaseItem item) {
        return item.localized(getResources().getStringArray(R.array.showcase_lamps));
    }

    private LookPreview showcaseScene(Settings previewSettings, SettingsModel.ProShowcaseItem item) {
        List<Map<String, Object>> buttons = new ArrayList<>(item.buttons.size());
        for (int i = 0; i < item.buttons.size(); i++) {
            buttons.add(Json.fields("id", "showcase_" + i, "label", item.buttons.get(i),
                    "action", item.buttonAction(i)));
        }
        Map<String, Object> sample = Json.fields(
                "category", item.category,
                "look", item.lookId, "icon", "mdi:lightbulb",
                "title", item.title,
                "message", item.message,
                "buttons", buttons);
        LookPreview scene = new LookPreview(this, new CardSpec(sample, previewSettings), false);
        scene.showTour(Look.builtin(item.lookId));
        return scene;
    }

    /** {@code codeScreen}: where this preview was opened from, for a code request made from it. */
    private void previewProShowcase(int startIndex, String codeScreen) {
        Settings previewSettings = new Settings("Herald", null, null, null);
        int[] size = previewSize(sh(.54f));
        int width = size[0], sceneH = size[1];

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);

        LinearLayout captionRow = new LinearLayout(this);
        captionRow.setOrientation(LinearLayout.HORIZONTAL);
        captionRow.setGravity(Gravity.CENTER_VERTICAL);
        captionRow.setPadding(0, 0, 0, sh(.012f));
        TextView caption = heading(captionRow, "", .020f, TEXT, false);
        caption.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1f));
        caption.setSingleLine(true);
        caption.setEllipsize(android.text.TextUtils.TruncateAt.END);
        TextView counter = heading(captionRow, "", .0185f, GOLD_TEXT, true);
        counter.setPadding(sh(.014f), 0, 0, 0);
        body.addView(captionRow, new LinearLayout.LayoutParams(-1, -2));

        FrameLayout stageWrap = new FrameLayout(this);
        body.addView(stageWrap, new LinearLayout.LayoutParams(-1, sceneH));

        final int[] index = new int[]{Math.floorMod(startIndex, SettingsModel.PRO_SHOWCASE.size())};
        final LookPreview[] activeScene = new LookPreview[1];
        Consumer<Boolean> showActive = animate -> {
            SettingsModel.ProShowcaseItem item = showcaseCopy(SettingsModel.proShowcaseAt(index[0]));
            caption.setText(item.lookName + " · " + item.highlight);
            counter.setText((index[0] + 1) + " / " + SettingsModel.PRO_SHOWCASE.size());
            LookPreview nextScene = showcaseScene(previewSettings, item);
            stageWrap.removeAllViews();
            stageWrap.addView(nextScene, new FrameLayout.LayoutParams(-1, sceneH));
            activeScene[0] = nextScene;
            if (animate) nextScene.arrive();
        };
        showActive.accept(false);

        LinearLayout card = dialogCard(getString(R.string.preview_pro), true, body);
        LinearLayout btnRow = dialogButtonRow(card);
        final Dialog[] holder = new Dialog[1];
        dialogSecondaryButton(btnRow, getString(R.string.close), sh(.014f), () -> {
            if (holder[0] != null) holder[0].dismiss();
        });
        dialogSecondaryButton(btnRow, getString(R.string.demo_short), sh(.014f), () -> {
            if (!currentPreview(holder[0])) return;
            closeDemo();
            demoRoom();
        });
        Button nextBtn = dialogSecondaryButton(btnRow, getString(R.string.next_look), sh(.014f), () -> {
            index[0] = Math.floorMod(index[0] + 1, SettingsModel.PRO_SHOWCASE.size());
            showActive.accept(true);
        });
        boolean playBuild = Entitlements.isPlayBuild();
        LinearLayout primaryBtn = accentCtaButton(
                btnRow,
                playBuild ? null : "mdi:qrcode-scan",
                playBuild ? getString(R.string.view_pro) : getString(R.string.activate_phone),
                true,
                () -> {
                    if (!currentPreview(holder[0])) return;
                    closeDemo();
                    openHeraldProSection(codeScreen);
                });
        primaryBtn.setLayoutParams(new LinearLayout.LayoutParams(-2, sh(.054f)));

        Dialog dialog = createFramelessDialog(card);
        holder[0] = dialog;
        dialog.setOnShowListener(ignored -> {
            if (activeScene[0] != null) activeScene[0].arrive();
        });
        presentFramelessDialog(dialog, width, nextBtn);
        watchPreview(dialog);
    }

    private String[][] proFeatures() {
        return new String[][]{
                {"mdi:monitor-dashboard", getString(R.string.pro_dash), getString(R.string.pro_dash_info)},
                {"mdi:camera", getString(R.string.pro_camera), getString(R.string.pro_camera_info)},
                {"mdi:view-grid", getString(R.string.pro_controls), getString(R.string.pro_controls_info)},
                {"mdi:remote", getString(R.string.pro_remote), getString(R.string.pro_remote_info)},
                {"mdi:auto-fix", getString(R.string.pro_looks), getString(R.string.pro_looks_info)},
                {"mdi:home-automation", getString(R.string.pro_whole), getString(R.string.pro_whole_info)}
        };
    }

    private FrameLayout proFeatureIcon(String name, boolean unlocked) {
        FrameLayout circle = new FrameLayout(this);
        GradientDrawable fill = new GradientDrawable();
        fill.setShape(GradientDrawable.OVAL);
        fill.setColor(unlocked ? GREEN_BG : 0x24e5b83b);
        circle.setBackground(fill);
        View icon = IconViews.make(this, name, sh(.022f), unlocked ? GREEN : GOLD_TEXT, null);
        if (icon != null) circle.addView(icon, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        return circle;
    }

    /** The feature names in one row. The last one repeats the page title and stays out. */
    private void addProFeatureStrip() {
        LinearLayout strip = new LinearLayout(this);
        strip.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-1, -2);
        slp.topMargin = sh(.032f);
        slp.bottomMargin = sh(.012f);
        rows.addView(strip, slp);
        String[][] features = proFeatures();
        for (int i = 0; i < features.length - 1; i++) {
            LinearLayout column = new LinearLayout(this);
            column.setOrientation(LinearLayout.VERTICAL);
            column.setGravity(Gravity.CENTER_HORIZONTAL);
            column.addView(proFeatureIcon(features[i][0], false), new LinearLayout.LayoutParams(sh(.044f), sh(.044f)));
            TextView title = heading(column, features[i][1], .0185f, TEXT, false);
            title.setGravity(Gravity.CENTER_HORIZONTAL);
            title.setMaxLines(2);
            title.setPadding(sh(.008f), sh(.010f), sh(.008f), 0);
            strip.addView(column, new LinearLayout.LayoutParams(0, -2, 1f));
        }
    }

    private void addProFeatureGrid(boolean unlocked) {
        if (!unlocked) {
            LinearLayout previewRow = new LinearLayout(this);
            previewRow.setOrientation(LinearLayout.HORIZONTAL);
            previewRow.setGravity(Gravity.CENTER_HORIZONTAL);
            previewRow.setClipChildren(false);
            LinearLayout.LayoutParams prp = new LinearLayout.LayoutParams(-1, -2);
            prp.topMargin = sh(.014f);
            rows.addView(previewRow, prp);

            Button sampleRoom = button(previewRow, getString(R.string.demo_safe));
            sampleRoom.setGravity(Gravity.CENTER);
            sampleRoom.setPadding(sh(.028f), 0, sh(.028f), 0);
            sampleRoom.setLayoutParams(new LinearLayout.LayoutParams(-1, sh(.056f)));
            bindLeftToRail(sampleRoom);
            sampleRoom.setOnClickListener(v -> demoRoom());
        }
        String[][] features = proFeatures();
        int gap = sh(.014f);
        for (int r = 0; r < 2; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
            rlp.topMargin = gap;
            rows.addView(row, rlp);
            for (int c = 0; c < 3; c++) {
                String[] f = features[r * 3 + c];
                LinearLayout tile = new LinearLayout(this);
                tile.setOrientation(LinearLayout.VERTICAL);
                tile.setBackground(cardBox(0xff17202c, 0xff131a24, unlocked ? 0x3366bb6a : 0x22e5b83b, .015f));
                tile.setPadding(sh(.018f), sh(.016f), sh(.018f), sh(.016f));

                LinearLayout top = new LinearLayout(this);
                top.setOrientation(LinearLayout.HORIZONTAL);
                top.setGravity(Gravity.CENTER_VERTICAL);
                FrameLayout iconCircle = proFeatureIcon(f[0], unlocked);
                LinearLayout.LayoutParams iclp = new LinearLayout.LayoutParams(sh(.038f), sh(.038f));
                iclp.rightMargin = sh(.012f);
                top.addView(iconCircle, iclp);

                TextView title = heading(top, f[1], .0195f, TEXT, true);
                title.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1f));
                title.setMaxLines(2);
                title.setEllipsize(android.text.TextUtils.TruncateAt.END);
                tile.addView(top);

                TextView desc = new TextView(this);
                desc.setText(f[2]);
                desc.setTextColor(MUTED);
                desc.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh(.0175f));
                desc.setLineSpacing(0f, 1.22f);
                desc.setPadding(0, sh(.009f), 0, 0);
                tile.addView(desc, new LinearLayout.LayoutParams(-1, -2));

                LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, -1, 1f);
                if (c > 0) tlp.leftMargin = gap;
                row.addView(tile, tlp);
            }
        }
    }

    private void addProFreeFooter(FreePolicy effective) {
        LinearLayout freeFoot = new LinearLayout(this);
        freeFoot.setOrientation(LinearLayout.HORIZONTAL);
        freeFoot.setGravity(Gravity.CENTER_VERTICAL);
        freeFoot.setBackground(cardBox(0xff131a24, 0xff11161f, 0x1affffff, .013f));
        freeFoot.setPadding(sh(.020f), sh(.013f), sh(.020f), sh(.013f));
        LinearLayout.LayoutParams ffp = new LinearLayout.LayoutParams(-1, -2);
        ffp.topMargin = sh(.016f);
        View fCheck = IconViews.make(this, "mdi:shield-check", sh(.022f), BLUE, null);
        if (fCheck != null) {
            LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(sh(.026f), sh(.026f));
            flp.rightMargin = sh(.012f);
            freeFoot.addView(fCheck, flp);
        }
        TextView freeTxt = new TextView(this);
        freeTxt.setText(getString(effective.existing ? R.string.pro_free_existing : R.string.pro_free,
                effective.buttons(), effective.controls(), effective.chips(), effective.looks()));
        freeTxt.setTextColor(MUTED);
        freeTxt.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh(.0175f));
        freeTxt.setLineSpacing(0f, 1.2f);
        freeFoot.addView(freeTxt, new LinearLayout.LayoutParams(0, -2, 1f));
        rows.addView(freeFoot, ffp);
    }

    private void heraldPro() {
        Entitlements ent = activeEntitlements();
        FreePolicy policy = ent.policy != null ? ent.policy : settingsPolicy;
        Map<String, Object> st = ent.status();
        boolean pro = Boolean.TRUE.equals(st.get("pro"));
        if (pro) {
            Object licId = st.get("id");
            String src = ("play".equals(st.get("source"))
                    || (licId instanceof String && ((String) licId).startsWith("gp_")))
                    ? "Google Play" : getString(R.string.pro_license);
            LinearLayout hero = new LinearLayout(this);
            hero.setOrientation(LinearLayout.VERTICAL);
            hero.setBackground(cardBox(0xff142822, 0xff111c1e, 0x7766bb6a, .018f));
            hero.setPadding(sh(.028f), sh(.024f), sh(.028f), sh(.024f));

            LinearLayout top = new LinearLayout(this);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);
            View crown = IconViews.make(this, "mdi:crown", sh(.032f), GOLD_LIGHT, null);
            if (crown != null) {
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(sh(.036f), sh(.036f));
                clp.rightMargin = sh(.010f);
                top.addView(crown, clp);
            }
            heading(top, "Herald", .034f, TEXT, true);
            TextView pb = proBadge(false);
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-2, -2);
            plp.leftMargin = sh(.012f);
            top.addView(pb, plp);
            View spacer = new View(this);
            top.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
            top.addView(statusPill(getString(R.string.active), GREEN, GREEN_BG, 0x7766bb6a));
            hero.addView(top);

            heading(hero, getString(R.string.pro_on_tv), .024f, TEXT, true)
                    .setPadding(0, sh(.012f), 0, sh(.005f));
            heading(hero, src + " · " + getString(R.string.pro_local),
                    .0195f, MUTED, false);
            rows.addView(hero, new LinearLayout.LayoutParams(-1, -2));

            addProFeatureGrid(true);

            if (!"play".equals(st.get("source"))) {
                Button deact = action(getString(R.string.deactivate), () -> confirm(
                        getString(R.string.pro_disable_ask),
                        getString(R.string.pro_disable_info),
                        getString(R.string.pro_disable),
                        () -> act(() -> { ent.clearLicense(); render(0); })));
                deact.setTextColor(0xffef9a9a);
                LinearLayout.LayoutParams dlp = (LinearLayout.LayoutParams) deact.getLayoutParams();
                dlp.topMargin = sh(.020f);
                deact.setLayoutParams(dlp);
            }
            return;
        }
        if (Entitlements.isPlayBuild()) {
            heading(rows, getString(R.string.pro_home), .034f, TEXT, true);
            String line = playUnavailable ? getString(R.string.play_unavailable)
                    : playStatus != null ? playStatus : getString(R.string.pro_offline);
            heading(rows, line, .021f, MUTED, false).setPadding(0, sh(.006f), 0, 0);
            if (playUnavailable) {
                addProFeatureGrid(false);
                addProFreeFooter(policy);
                tipsAction();
                return;
            }

            LinearLayout plans = buttonRow(.024f);
            String checking = getString(R.string.play_check);
            Button buyPro = planCard(plans, "mdi:crown", GOLD_MID, GOLD_TEXT, GOLD_INK, "Herald Pro",
                    playPrice == null ? checking : playPrice, playPrice != null,
                    getString(R.string.pro_plan), getString(R.string.buy_pro));
            buyPro.setTag(BUY_TAG);
            bindLeftToRail(buyPro);
            buyPro.setOnClickListener(v -> afterBuy(playStore != null && playStore.buy(this, PlayStore.PRODUCT_ID)));
            if (supporterPrice != null || !playLoaded) {
                Button support = planCard(plans, "mdi:heart", HEART, HEART_TEXT, Color.WHITE,
                        getString(R.string.supporter_title),
                        supporterPrice == null ? checking : supporterPrice, supporterPrice != null,
                        getString(R.string.supporter_info), getString(R.string.buy_supporter));
                support.setOnClickListener(v -> afterBuy(playStore != null && playStore.buy(this, PlayStore.SUPPORTER_ID)));
            }

            LinearLayout more = buttonRow(.022f);
            bindLeftToRail(quietButton(more, R.string.restore, () -> restorePlay()));
            quietButton(more, R.string.preview_pro, () -> previewProShowcase(0, ProClient.SCREEN_PRO_PAGE));
            quietButton(more, R.string.demo_try, this::demoRoom);

            addProFeatureStrip();
            addProFreeFooter(policy);
            tipsAction();
            return;
        }
        if (proBusy) {
            LinearLayout waitCard = new LinearLayout(this);
            waitCard.setOrientation(LinearLayout.VERTICAL);
            waitCard.setBackground(cardBox(0xff182230, 0xff121924, 0x55e5b83b, .018f));
            waitCard.setPadding(sh(.030f), sh(.028f), sh(.030f), sh(.028f));
            LinearLayout head = new LinearLayout(this);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);
            heading(head, "Herald", .032f, TEXT, true);
            TextView pb = proBadge(false);
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-2, -2);
            plp.leftMargin = sh(.012f);
            head.addView(pb, plp);
            waitCard.addView(head);
            heading(waitCard, getString(R.string.pro_request), .022f, MUTED, false)
                    .setPadding(0, sh(.012f), 0, 0);
            rows.addView(waitCard, new LinearLayout.LayoutParams(-1, -2));
            Button cancel = action(getString(R.string.cancel), () -> { stopProPoll(); render(0); });
            LinearLayout.LayoutParams clp = (LinearLayout.LayoutParams) cancel.getLayoutParams();
            clp.topMargin = sh(.016f);
            cancel.setLayoutParams(clp);
            return;
        }
        if (proCode != null && proUrl != null) {
            int accent = proSupporter ? HEART : GOLD_MID, accentText = proSupporter ? HEART_TEXT : GOLD_TEXT;
            LinearLayout hdr = new LinearLayout(this);
            hdr.setOrientation(LinearLayout.HORIZONTAL);
            hdr.setGravity(Gravity.CENTER_VERTICAL);
            View crown = IconViews.make(this, proSupporter ? "mdi:heart" : "mdi:crown", sh(.032f),
                    proSupporter ? HEART : GOLD_LIGHT, null);
            if (crown != null) {
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(sh(.036f), sh(.036f));
                clp.rightMargin = sh(.010f);
                hdr.addView(crown, clp);
            }
            heading(hdr, getString(proSupporter ? R.string.supporter_title : R.string.pro_activate), .034f, TEXT, true);
            if (!proSupporter) {
                LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-2, -2);
                plp.leftMargin = sh(.012f);
                hdr.addView(proBadge(false), plp);
            }
            View sp = new View(this);
            hdr.addView(sp, new LinearLayout.LayoutParams(0, 1, 1f));
            hdr.addView(statusPill(priceText(proSupporter ? supporterPrice : proPrice), accentText,
                    alpha(accent, 0x26), alpha(accent, 0x66)));
            hdr.setPadding(0, 0, 0, sh(.016f));
            rows.addView(hdr, new LinearLayout.LayoutParams(-1, -2));

            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setBackground(cardBox(0xff182230, 0xff121924, alpha(accent, 0x66), .020f));
            int pad = sh(.028f);
            card.setPadding(pad, pad, pad, pad);

            FrameLayout qrFrame = new FrameLayout(this);
            GradientDrawable qrBg = new GradientDrawable();
            qrBg.setColor(0xffffffff);
            qrBg.setCornerRadius(sh(.016f));
            qrFrame.setBackground(qrBg);
            int qrPad = sh(.012f);
            qrFrame.setPadding(qrPad, qrPad, qrPad, qrPad);
            int qrPx = sh(.33f);
            android.widget.ImageView qrView = new android.widget.ImageView(this);
            qrView.setImageBitmap(renderQrBitmap(proUrl, qrPx));
            qrView.setContentDescription(getString(R.string.pro_qr_label));
            qrFrame.addView(qrView, new FrameLayout.LayoutParams(qrPx, qrPx));
            card.addView(qrFrame, new LinearLayout.LayoutParams(-2, -2));

            LinearLayout info = new LinearLayout(this);
            info.setOrientation(LinearLayout.VERTICAL);
            info.setPadding(sh(.034f), 0, 0, 0);
            heading(info, getString(R.string.pro_scan), .027f, TEXT, true);
            heading(info, getString(R.string.pro_choose), .021f, MUTED, false)
                    .setPadding(0, sh(.008f), 0, sh(.020f));

            LinearLayout codeBox = new LinearLayout(this);
            codeBox.setOrientation(LinearLayout.VERTICAL);
            codeBox.setBackground(cardBox(0xff101824, 0xff0d131d, 0x443ba3e0, .014f));
            codeBox.setPadding(sh(.020f), sh(.014f), sh(.020f), sh(.014f));
            heading(codeBox, getString(R.string.pro_manual), .0185f, MUTED, false);
            TextView codeText = heading(codeBox, proCode, .040f, accentText, true);
            codeText.setLetterSpacing(0.14f);
            codeText.setPadding(0, sh(.004f), 0, 0);
            info.addView(codeBox, new LinearLayout.LayoutParams(-1, -2));

            LinearLayout waitRow = new LinearLayout(this);
            waitRow.setOrientation(LinearLayout.HORIZONTAL);
            waitRow.setGravity(Gravity.CENTER_VERTICAL);
            waitRow.setPadding(0, sh(.020f), 0, 0);
            View dot = new View(this);
            GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.OVAL);
            dotBg.setColor(GREEN);
            dot.setBackground(dotBg);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(sh(.011f), sh(.011f));
            dlp.rightMargin = sh(.010f);
            waitRow.addView(dot, dlp);
            heading(waitRow, getString(R.string.pro_wait), .020f, TEXT, false);
            info.addView(waitRow);

            heading(info, getString(R.string.pro_sharing), .0185f, MUTED, false)
                    .setPadding(0, sh(.008f), 0, 0);

            card.addView(info, new LinearLayout.LayoutParams(0, -2, 1f));
            rows.addView(card, new LinearLayout.LayoutParams(-1, -2));

            LinearLayout btnRow = new LinearLayout(this);
            btnRow.setOrientation(LinearLayout.HORIZONTAL);
            btnRow.setClipChildren(false);
            LinearLayout.LayoutParams brp = new LinearLayout.LayoutParams(-1, -2);
            brp.topMargin = sh(.020f);
            rows.addView(btnRow, brp);

            Button fresh = button(btnRow, getString(R.string.pro_new_code));
            fresh.setGravity(Gravity.CENTER);
            fresh.setPadding(sh(.028f), 0, sh(.028f), 0);
            LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(-2, sh(.056f));
            flp.rightMargin = sh(.014f);
            fresh.setLayoutParams(flp);
            bindLeftToRail(fresh);
            fresh.setOnClickListener(v -> act(() -> startProActivation(ProClient.SCREEN_PRO_PAGE, proSupporter)));

            Button cancel = button(btnRow, getString(R.string.cancel));
            cancel.setGravity(Gravity.CENTER);
            cancel.setTextColor(MUTED);
            cancel.setPadding(sh(.028f), 0, sh(.028f), 0);
            cancel.setLayoutParams(new LinearLayout.LayoutParams(-2, sh(.056f)));
            cancel.setOnClickListener(v -> { stopProPoll(); render(0); });
            stayOnDown(btnRow);
            return;
        }

        heading(rows, getString(R.string.pro_home), .034f, TEXT, true);
        heading(rows, getString(R.string.pro_offline), .021f, MUTED, false).setPadding(0, sh(.006f), 0, 0);
        if (proError != null) heading(rows, proError, .021f, RED, false).setPadding(0, sh(.010f), 0, 0);

        // Both cards open the QR code. The person pays on the phone, and the amounts come with the code.
        LinearLayout plans = buttonRow(.024f);
        String once = getString(R.string.plan_once);
        Button buyPro = planCard(plans, "mdi:crown", GOLD_MID, GOLD_TEXT, GOLD_INK, "Herald Pro",
                proPrice == null ? once : proPrice, proPrice != null,
                getString(R.string.pro_plan), getString(R.string.buy_pro));
        bindLeftToRail(buyPro);
        buyPro.setOnClickListener(v -> startProActivation(ProClient.SCREEN_PRO_PAGE, false));
        planCard(plans, "mdi:heart", HEART, HEART_TEXT, Color.WHITE, getString(R.string.supporter_title),
                supporterPrice == null ? once : supporterPrice, supporterPrice != null,
                getString(R.string.supporter_info), getString(R.string.buy_supporter))
                .setOnClickListener(v -> startProActivation(ProClient.SCREEN_PRO_PAGE, true));

        centered(R.string.pro_qr_help, .022f);
        LinearLayout more = buttonRow(.016f);
        bindLeftToRail(quietButton(more, R.string.activate_phone,
                () -> startProActivation(ProClient.SCREEN_PRO_PAGE, false)));
        quietButton(more, R.string.preview_pro, () -> previewProShowcase(0, ProClient.SCREEN_PRO_PAGE));
        quietButton(more, R.string.demo_try, this::demoRoom);

        addProFeatureStrip();
        if ("standard".equals(HeraldService.detectEdition(this)) && !RemoteShortcutHost.supportedByBuildOrAddon(this)) {
            centered(R.string.pro_keys, .008f);
        }
        addProFreeFooter(policy);
        tipsAction();
        if (service == null) stayOnDown(more); // No reminder button below.
    }

    private void centered(int text, float top) {
        TextView line = heading(rows, getString(text), .0195f, MUTED, false);
        line.setGravity(Gravity.CENTER_HORIZONTAL);
        line.setPadding(0, sh(top), 0, 0);
    }

    private void afterBuy(boolean purchaseSheetOpened) {
        if (purchaseSheetOpened) return;
        playStatus = getString(R.string.play_later);
        render(0);
    }

    private void tipsAction() {
        if (service == null || service.showcase == null || !ShowcasePolicy.ENABLED) return;
        ShowcasePolicy tips = service.showcase;
        action(getString(tips.reminders() ? R.string.tips_never : R.string.tips_enable), () -> {
            if (!tips.setReminders(!tips.reminders())) feedback(getString(R.string.tips_failed));
            else if (tips.reminders()) feedback(getString(R.string.tips_enabled));
            render(0);
        });
    }

    private LinearLayout buttonRow(float topMargin) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_HORIZONTAL);
        row.setClipChildren(false);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = sh(topMargin);
        rows.addView(row, params);
        return row;
    }

    /** Down on the last row would otherwise jump to the menu on the left and open another page. */
    private static void stayOnDown(LinearLayout row) {
        for (int i = 0; i < row.getChildCount(); i++) {
            View button = row.getChildAt(i);
            button.setId(View.generateViewId());
            button.setNextFocusDownId(button.getId());
        }
    }

    private Button quietButton(LinearLayout row, int label, Runnable run) {
        Button button = button(row, getString(label));
        button.setGravity(Gravity.CENTER);
        button.setPadding(sh(.024f), 0, sh(.024f), 0);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, sh(.052f));
        if (row.getChildCount() > 1) params.leftMargin = sh(.014f);
        button.setLayoutParams(params);
        button.setOnClickListener(v -> run.run());
        return button;
    }

    private static int alpha(int color, int alpha) { return color & 0xffffff | alpha << 24; }

    /** One offer with its own color. The card lights up and its icon beats once when the Buy button gets focus. */
    private Button planCard(LinearLayout plans, String icon, int accent, int accentText, int ink,
                            String name, String price, boolean priced, String info, String buy) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setClipChildren(false);
        card.setPadding(sh(.028f), sh(.020f), sh(.028f), sh(.030f));
        GradientDrawable idle = cardBox(alpha(accent, 0x1f), alpha(accent, 0x08), alpha(accent, 0x55), .024f);
        GradientDrawable lit = cardBox(alpha(accent, 0x42), alpha(accent, 0x12), accent, .024f);
        card.setBackground(idle);

        FrameLayout mark = new FrameLayout(this);
        GradientDrawable glow = new GradientDrawable();
        glow.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        glow.setGradientRadius(sh(.056f));
        glow.setColors(new int[]{alpha(accent, 0x70), alpha(accent, 0)});
        mark.setBackground(glow);
        View symbol = IconViews.make(this, icon, sh(.062f), accent, null);
        if (symbol != null) mark.addView(symbol, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        card.addView(mark, new LinearLayout.LayoutParams(sh(.112f), sh(.112f)));

        heading(card, name, .029f, TEXT, true).setGravity(Gravity.CENTER_HORIZONTAL);
        TextView amount = heading(card, price, priced ? .050f : .026f, accentText, true);
        amount.setSingleLine(true);
        amount.setGravity(Gravity.CENTER_HORIZONTAL);
        amount.setPadding(0, sh(.006f), 0, sh(.006f));
        TextView text = heading(card, info, .021f, MUTED, false);
        text.setGravity(Gravity.CENTER_HORIZONTAL);
        // Keeps both buttons level when one text needs more lines.
        card.addView(new Space(this), new LinearLayout.LayoutParams(0, 0, 1f));

        Button button = button(card, buy);
        button.setGravity(Gravity.CENTER);
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        button.setMinWidth(sh(.36f));
        button.setPadding(sh(.028f), 0, sh(.028f), 0);
        StateListDrawable fill = new StateListDrawable();
        fill.addState(new int[]{android.R.attr.state_focused}, shapeStroke(accent, 0));
        fill.addState(new int[0], shapeStroke(alpha(accent, 0x2b), alpha(accent, 0x80)));
        button.setBackground(fill);
        button.setTextColor(new ColorStateList(new int[][]{{android.R.attr.state_focused}, {}}, new int[]{ink, accentText}));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(-2, sh(.060f));
        blp.topMargin = sh(.020f);
        button.setLayoutParams(blp);
        button.setOnFocusChangeListener((v, focused) -> {
            scale(v, focused);
            card.setBackground(focused ? lit : idle);
            mark.animate().cancel();
            if (focused) mark.animate().scaleX(1.2f).scaleY(1.2f).setDuration(150)
                    .withEndAction(() -> mark.animate().scaleX(1f).scaleY(1f).setDuration(240));
            else mark.animate().scaleX(1f).scaleY(1f).setDuration(120);
        });

        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, -1, 1f);
        if (plans.getChildCount() > 0) clp.leftMargin = sh(.022f);
        plans.addView(card, clp);
        return button;
    }

    /** The amount comes with the activation code, so that a TV never shows an old price. */
    private String priceText(String price) {
        return price == null ? getString(R.string.pro_once) : getString(R.string.pro_price, price);
    }

    private void startProActivation(String screen, boolean supporter) {
        final int gen = ++proSessionGen;
        proBusy = true;
        proError = null;
        proCode = null;
        proPollToken = null;
        proUrl = null;
        proConsecutiveErrors = 0;
        proDeadlineElapsedMs = 0L;
        proMaxDeadlineElapsedMs = 0L;
        render(0);
        final String devId = activeDeviceId();
        final String platform = UsageReporter.detectPlatform(
                getPackageManager().hasSystemFeature("amazon.hardware.fire_tv"), Build.MANUFACTURER);
        Thread t = new Thread(() -> {
            try {
                ProClient.StartResult res = ProClient.startDevice(devId, platform, screen);
                main.post(() -> {
                    if (gen != proSessionGen || !started) return;
                    proBusy = false;
                    proCode = res.code;
                    proPollToken = res.pollToken;
                    proSupporter = supporter && res.supporterUrl != null;
                    proUrl = proSupporter ? res.supporterUrl : res.url;
                    proPrice = res.price;
                    supporterPrice = res.supporterPrice;
                    long now = SystemClock.elapsedRealtime();
                    proDeadlineElapsedMs = now + res.expiresIn * 1000L;
                    proMaxDeadlineElapsedMs = now + 35L * 60_000L;
                    render(0);
                    scheduleProPoll(gen, res.code, res.pollToken, 3000L);
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (gen != proSessionGen || !started) return;
                    proBusy = false;
                    proError = "Could not reach herald.tbrkr.co (" + (e.getMessage() == null ? "offline" : e.getMessage()) + ")";
                    render(0);
                });
            }
        }, "herald-pro-start");
        t.setDaemon(true);
        t.start();
    }

    private void scheduleProPoll(final int gen, final String code, final String pollToken, long delayMs) {
        main.postDelayed(() -> {
            if (gen != proSessionGen || !started) return;
            if (activeEntitlements().isPro()) {
                stopProPoll();
                feedback(getString(R.string.pro_active));
                render(0);
                return;
            }
            if (proDeadlineElapsedMs > 0L && SystemClock.elapsedRealtime() >= proDeadlineElapsedMs) {
                stopProPoll();
                proError = getString(R.string.expired);
                render(0);
                return;
            }
            Thread t = new Thread(() -> {
                try {
                    ProClient.PollResult res = ProClient.pollDevice(code, pollToken);
                    main.post(() -> {
                        if (gen != proSessionGen || !started) return;
                        boolean hadTransient = proConsecutiveErrors >= 3;
                        proConsecutiveErrors = 0;
                        if (hadTransient && proError != null) {
                            proError = null;
                            render(0);
                        }
                        if ("approved".equals(res.status) && res.token != null) {
                            try {
                                activeEntitlements().activate(res.token);
                                stopProPoll();
                                feedback(getString(R.string.pro_active));
                                render(0);
                                Thread ack = new Thread(() -> {
                                    try { ProClient.ackDevice(code, pollToken); }
                                    catch (Exception ignored) { /* best effort; TV already persisted license */ }
                                }, "herald-pro-ack");
                                ack.setDaemon(true);
                                ack.start();
                            } catch (Api.Failure bad) {
                                stopProPoll();
                                proError = bad.status >= 500
                                        ? "Approved on your phone. This TV couldn’t save the license. Try again."
                                        : "This TV couldn’t verify the license. Try activating again.";
                                render(0);
                            }
                        } else if ("expired".equals(res.status)) {
                            stopProPoll();
                            proError = getString(R.string.expired);
                            render(0);
                        } else {
                            // Extend local polling deadline when the Worker extends the session during checkout.
                            if (res.expiresIn > 0) {
                                long extended = SystemClock.elapsedRealtime() + res.expiresIn * 1000L;
                                if (proMaxDeadlineElapsedMs > 0L) {
                                    extended = Math.min(extended, proMaxDeadlineElapsedMs);
                                }
                                if (extended > proDeadlineElapsedMs) {
                                    proDeadlineElapsedMs = extended;
                                }
                            }
                            scheduleProPoll(gen, code, pollToken, 3000L);
                        }
                    });
                } catch (Exception transientErr) {
                    main.post(() -> {
                        if (gen != proSessionGen || !started) return;
                        proConsecutiveErrors++;
                        // Keep the live code active across brief outages with capped backoff until the code deadline.
                        long backoffMs = Math.min(10_000L, 3000L + (proConsecutiveErrors - 1) * 2000L);
                        if (proConsecutiveErrors == 3) {
                            proError = getString(R.string.pro_retry);
                            render(0);
                        }
                        scheduleProPoll(gen, code, pollToken, backoffMs);
                    });
                }
            }, "herald-pro-poll");
            t.setDaemon(true);
            t.start();
        }, delayMs);
    }

    static android.graphics.Bitmap renderQrBitmap(String text, int targetPx) {
        QrCode qr = QrCode.encodeText(text);
        int border = 4;
        int dim = qr.size + border * 2;
        int scale = Math.max(2, targetPx / dim);
        int imgSize = dim * scale;
        int[] pixels = new int[imgSize * imgSize];
        Arrays.fill(pixels, 0xffffffff);
        for (int y = 0; y < qr.size; y++) {
            for (int x = 0; x < qr.size; x++) {
                if (!qr.getModule(x, y)) continue;
                int py0 = (y + border) * scale;
                int px0 = (x + border) * scale;
                for (int dy = 0; dy < scale; dy++) {
                    int row = (py0 + dy) * imgSize + px0;
                    for (int dx = 0; dx < scale; dx++) pixels[row + dx] = 0xff000000;
                }
            }
        }
        return android.graphics.Bitmap.createBitmap(pixels, imgSize, imgSize, android.graphics.Bitmap.Config.ARGB_8888);
    }

    private void showUpdateDialog(String edition, String editionLabel) {
        String shortPath = "remote_shortcut".equals(edition) ? "/dl/remote-shortcut" : "/dl/standard";
        String downloaderCode = "remote_shortcut".equals(edition) ? "9414112" : "7352769";
        String shortUrl = Entitlements.PRO_BASE_URL + shortPath;
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.HORIZONTAL);
        body.setGravity(Gravity.CENTER_VERTICAL);

        int qrPx = sh(.28f);
        android.widget.ImageView qrView = new android.widget.ImageView(this);
        qrView.setImageBitmap(renderQrBitmap(shortUrl, qrPx));
        qrView.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(qrPx, qrPx);
        qlp.rightMargin = sh(.024f);
        body.addView(qrView, qlp);

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        body.addView(info, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView ver = new TextView(this);
        ver.setText("Installed: v" + HeraldService.VERSION + " (" + editionLabel + ")");
        ver.setTextColor(TEXT);
        ver.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh(.022f));
        ver.setTypeface(null, android.graphics.Typeface.BOLD);
        info.addView(ver);

        TextView link = new TextView(this);
        link.setText(shortUrl.replace("https://", ""));
        link.setTextColor(BLUE);
        link.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh(.020f));
        link.setPadding(0, sh(.008f), 0, 0);
        info.addView(link);

        TextView note = new TextView(this);
        note.setText("Use Downloader (code " + downloaderCode + "), Obtainium or Home Assistant with ADB. Herald never asks for Install unknown apps.");
        note.setTextColor(MUTED);
        note.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh(.018f));
        note.setLineSpacing(0f, 1.25f);
        note.setPadding(0, sh(.010f), 0, 0);
        info.addView(note);

        if ("standard".equals(edition)) {
            TextView switchNote = new TextView(this);
            switchNote.setText(RemoteShortcutHost.supportedByBuildOrAddon(this)
                    ? "Herald Remote Keys runs your remote keys and Home and Back commands. For current app and media details, install the Remote shortcut APK over Herald from herald.tbrkr.co/dl/remote-shortcut (Downloader code 9414112)."
                    : "For remote keys and Home and Back commands, install the Herald Remote Keys add-on from herald.tbrkr.co/dl/remote-keys (Downloader code 9247254). For current app and media details too, install the Remote shortcut APK over Herald from herald.tbrkr.co/dl/remote-shortcut (Downloader code 9414112).");
            switchNote.setTextColor(MUTED);
            switchNote.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh(.0175f));
            switchNote.setLineSpacing(0f, 1.25f);
            switchNote.setPadding(0, sh(.008f), 0, 0);
            info.addView(switchNote);
        }

        TextView status = new TextView(this);
        status.setText("Choose Check for update to find the latest GitHub release.");
        status.setTextColor(MUTED);
        status.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh(.0185f));
        status.setLineSpacing(0f, 1.25f);
        status.setPadding(0, sh(.014f), 0, sh(.014f));
        info.addView(status);

        final Dialog[] holder = new Dialog[1];
        final LinearLayout[] checkRef = new LinearLayout[1];
        java.util.function.BiConsumer<Integer, String> finish = (color, text) -> main.post(() -> {
            if (holder[0] == null || !holder[0].isShowing()) return;
            if (checkRef[0] != null) checkRef[0].setEnabled(true);
            status.setTextColor(color);
            status.setText(text);
        });
        LinearLayout checkBtn = accentCtaButton(info, "mdi:refresh", getString(R.string.check_update), false, () -> {
            if (checkRef[0] != null) checkRef[0].setEnabled(false);
            status.setTextColor(MUTED);
            status.setText("Checking herald.tbrkr.co…");
            Thread t = new Thread(() -> {
                try {
                    ProClient.LatestRelease rel = ProClient.fetchLatestRelease(edition);
                    if (Setup.isNewerVersion(HeraldService.VERSION, rel.version))
                        finish.accept(GREEN, "Version " + rel.version + " is available. Scan the QR code or update in Home Assistant.");
                    else finish.accept(TEXT, "Up to date (v" + HeraldService.VERSION + ").");
                } catch (ProClient.HttpStatusException e) {
                    finish.accept(0xffef9a9a, e.statusCode >= 500
                            ? "Release details unavailable (HTTP " + e.statusCode + "). Try again later."
                            : "Update check failed (HTTP " + e.statusCode + ").");
                } catch (Exception e) {
                    finish.accept(0xffef9a9a, "Could not reach herald.tbrkr.co");
                }
            }, "herald-update-check");
            t.setDaemon(true);
            t.start();
        });
        checkRef[0] = checkBtn;
        checkBtn.setLayoutParams(new LinearLayout.LayoutParams(-2, sh(.052f)));

        holder[0] = showStyledDialog(getString(R.string.update_herald), false, body, null, getString(R.string.close), false, true, null);
    }

    private void diagnostics() {
        String edition = HeraldService.detectEdition(this);
        String editionLabel = "play".equals(edition) ? "Play"
                : "remote_shortcut".equals(edition) ? "Remote shortcut" : "Standard";
        line("Herald " + HeraldService.VERSION);
        line("Edition  " + editionLabel);
        boolean addon = "addon".equals(RemoteShortcutHost.provider(this));
        if (addon) line("Remote keys  Herald Remote Keys add-on");
        if ("standard".equals(edition)) {
            line(addon ? "For current app and media details, see Update Herald for the Remote shortcut APK."
                    : "For remote keys, install the Herald Remote Keys add-on. For current app and media details, see Update Herald for the Remote shortcut APK.");
        }
        privacyRow();
        if (Entitlements.isPlayBuild()) {
            // Google Play takes a rating only from a TV that installed Herald there, and the listing
            // takes it from the remote. No other edition has a listing to rate.
            action(getString(R.string.rate_play), () -> openPlayListing(getPackageName(), R.string.rate_no_store));
        } else {
            action(getString(R.string.update_herald), () -> showUpdateDialog(edition, editionLabel));
        }
        if (!receiving || service == null) return;
        group("device", "name");
        if (!moreOptions()) return;
        group("device", "port");
        line("Device ID  " + service.deviceId());
        Object licId = activeEntitlements().status().get("id");
        if (licId instanceof String) line("Herald Pro license  " + licId);
        List<String> addresses = addresses();
        if (addresses.isEmpty()) line("No active network");
        for (String address : addresses) line("Address  " + address);
        if (service.assignedName() != null) line("Discovery name  " + service.assignedName());
        boolean overlay = service.overlayAllowed();
        line("Overlay permission  " + (overlay ? "allowed" : "missing"));
        boolean exempt = getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(getPackageName());
        line("Battery exemption  " + (exempt ? "Exempt" : "Not exempt"));
        line("Media3  " + Libs.media3());
        EventLog log = service.events();
        List<?> recent = (List<?>)log.await(Math.max(0, log.latest()-20), 0).get("events");
        line("Recent events");
        for (int i = Math.max(0, recent.size()-20); i < recent.size(); i++) line(Json.stringify(recent.get(i)));
        action("Refresh diagnostics", () -> render(rows.getChildCount()-1));
    }

    private LinearLayout valueRow(String title, String display, String help) {
        return valueRow(title, display, help, false);
    }

    private LinearLayout valueRow(String title, String display, String help, boolean showProBadge) {
        LinearLayout row = new LinearLayout(this) {
            @Override public CharSequence getAccessibilityClassName() { return Button.class.getName(); }
        };
        styleRow(row);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.setPadding(0, sh(.008f), sh(.018f), sh(.008f));
        row.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout titleLine = new LinearLayout(this);
        titleLine.setOrientation(LinearLayout.HORIZONTAL);
        titleLine.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = heading(titleLine, title, .0225f, TEXT, false);
        styleText(name);
        if (showProBadge) {
            TextView pb = proBadge(true);
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-2, -2);
            plp.leftMargin = sh(.010f);
            titleLine.addView(pb, plp);
        }
        labels.addView(titleLine, new LinearLayout.LayoutParams(-1, -2));
        if (help != null) heading(labels, help, .0175f, MUTED, false);
        labels.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        row.getLayoutParams().height = LinearLayout.LayoutParams.WRAP_CONTENT;
        row.setMinimumHeight(sh(.056f));
        TextView current = heading(row, display, .0225f, TEXT, false);
        styleText(current);
        current.setTextColor(0xffb5d8eb);
        current.setMaxWidth(Math.round(.38f * getResources().getDisplayMetrics().widthPixels));
        row.setContentDescription(title + (showProBadge ? ", Pro" : "") + (display.isEmpty() ? "" : ", " + display)
                + (help == null ? "" : ". " + help));
        row.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        name.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        current.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        rows.addView(row);
        return row;
    }

    /** Shows {@code value} at the end of a {@link #valueRow} in place of its text. */
    private static void replaceValue(LinearLayout row, View value) {
        row.removeViewAt(row.getChildCount() - 1);
        row.addView(value);
    }

    private void field(String key, Object value, Consumer<Object> put) {
        field(key, value, put, choices(key, value));
    }

    private static boolean showStops(Map<String,Object> style) {
        return !"solid".equals(SurfaceStyle.fillKind((String) style.get("surface")))
                || !"auto".equals(style.getOrDefault("gradient_stops", "auto"));
    }

    private void gradientFields(Object value, Consumer<Object> put) {
        String[] parts = (value == null || "auto".equals(value) ? SurfaceStyle.DEFAULT_STOPS : value.toString()).split(",");
        String[] names = {"gradient_start", "gradient_middle", "gradient_end"};
        int[] positions = new int[3];
        for (int i = 0; i < 3; i++) positions[i] = Integer.parseInt(parts[i].split("@")[1]);
        for (int i = 0; i < 3; i++) {
            final int index = i;
            String color = parts[i].split("@")[0];
            Consumer<String> replace = token -> {
                String[] next = parts.clone();
                next[index] = token;
                String raw = String.join(",", next);
                put.accept(SurfaceStyle.DEFAULT_STOPS.equals(raw) ? "auto" : raw);
            };
            List<Object> colors = new ArrayList<>(Arrays.asList(("auto " + COLORS).split(" ")));
            if (!colors.contains(color)) colors.add(color);
            field(names[i] + "_color", color, next -> {
                if (!"auto".equals(next) && !Style.validColor(next)) {
                    feedback("Enter auto, #RRGGBB or #AARRGGBB");
                    return;
                }
                replace.accept(next + "@" + positions[index]);
            }, colors);
            List<Object> offsets = new ArrayList<>();
            int min = i == 0 ? 0 : positions[i - 1] + 1;
            int max = i == 2 ? 100 : positions[i + 1] - 1;
            for (int p = min; p <= max; p++) offsets.add(p);
            field(names[i] + "_position", positions[i], next -> replace.accept(color + "@" + next), offsets);
        }
        int row = rows.getChildCount();
        action("Reset gradient stops", () -> { put.accept("auto"); render(row); });
    }

    private void field(String key, Object value, Consumer<Object> put, List<Object> choices) {
        if ("pattern_tile".equals(key)) {
            if (!"auto".equals(value)) {
                int row = rows.getChildCount();
                action("Reset imported pattern", () -> confirm("Remove the custom tile?",
                        "Custom will use the default diamond. Keep your original design code to restore it.",
                        "Reset tile", () -> { put.accept("auto"); render(row); }));
            }
            return;
        }
        if ("gradient_stops".equals(key)) {
            gradientFields(value, put);
            return;
        }
        boolean isPro = activeEntitlements().isPro();
        String title = SettingsModel.fieldLabel(key);
        String display = SettingsModel.fieldValue(key, value);
        if ("chip_look".equals(key) && value instanceof String && service != null) {
            Look assigned = service.settings().look((String) value);
            if (assigned != null) display = label(assigned.name);
        }
        if (choices != null && value instanceof String && choices.contains(value)
                && display.equals(value) && display.matches("[a-z][a-z_]*")) display = label(display.replace('_', ' '));
        boolean showProBadge = !isPro && (SettingsModel.isProStyleField(key)
                || ("button_style".equals(key) && Style.proButton(value))
                || ("chip_layout".equals(key) && Settings.isProChipLayout(value))
                || ("chip_look".equals(key) && value instanceof String && Entitlements.isProBuiltinLook((String) value)));
        int index = rows.getChildCount();
        Consumer<Object> save = next -> { put.accept(next); render(index); };
        LinearLayout row = valueRow(title, display, SettingsModel.help(key), showProBadge);

        if ("chip_look".equals(key) && service != null) {
            TextView chev = heading(row, "  ›", .026f, SUBTLE, false);
            chev.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            bindLeftToRail(row);
            row.setOnClickListener(v -> {
                List<Map<String, Object>> allLooks = service.settings().looks();
                String[] ids = new String[allLooks.size()];
                String[] names = new String[allLooks.size()];
                boolean[] proFlags = new boolean[allLooks.size()];
                int sel = -1;
                for (int i = 0; i < allLooks.size(); i++) {
                    String lid = (String) allLooks.get(i).get("id");
                    Look lo = service.settings().look(lid);
                    ids[i] = lid;
                    names[i] = lo != null ? label(lo.name) : lid;
                    proFlags[i] = !isPro && Entitlements.isProBuiltinLook(lid);
                    if (lid.equals(value)) sel = i;
                }
                showStyledListDialog("Chip Look", names, proFlags, sel, which -> save.accept(ids[which]));
            });
            return;
        }

        boolean isBool = value instanceof Boolean;
        if (isBool) {
            replaceValue(row, toggleSwitch((Boolean) value));
        } else if (choices != null) {
            LinearLayout valWrap = new LinearLayout(this);
            valWrap.setOrientation(LinearLayout.HORIZONTAL);
            valWrap.setGravity(Gravity.CENTER_VERTICAL);
            TextView leftChev = heading(valWrap, "‹ ", .024f, 0x33ffffff, true);
            if (Style.validColor(value)) {
                View swatch = new View(this);
                GradientDrawable fill = shape(Color.parseColor((String)value), false);
                fill.setStroke(1, 0xffb5bdc5);
                swatch.setBackground(fill);
                LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(sh(.024f), sh(.024f));
                size.setMarginEnd(sh(.010f));
                valWrap.addView(swatch, size);
            }
            TextView valText = heading(valWrap, display, .0225f, 0xffb5d8eb, false);
            styleText(valText);
            valText.setTextColor(0xffb5d8eb);
            valText.setMaxWidth(Math.round(.34f * getResources().getDisplayMetrics().widthPixels));
            TextView rightChev = heading(valWrap, " ›", .024f, 0x33ffffff, true);
            valWrap.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            replaceValue(row, valWrap);
            row.setOnFocusChangeListener((v, focus) -> {
                scale(v, focus);
                int c = focus ? 0xff7fd0fa : 0x33ffffff;
                leftChev.setTextColor(c);
                rightChev.setTextColor(c);
            });
        }

        IntConsumer step = dir -> {
            if (choices == null) return;
            int pos = choices.indexOf(value);
            if (pos >= 0) pos = Math.floorMod(pos + dir, choices.size());
            else if (value instanceof Number || key.startsWith("night_")) {
                // Custom API values (e.g. 12 seconds) move to the next available step.
                pos = dir > 0 ? 0 : choices.size()-1;
                for (int i = 0; i < choices.size(); i++) {
                    Object option = choices.get(i);
                    int cmp = value instanceof Number ? Integer.compare((int)option, ((Number)value).intValue())
                            : option.toString().compareTo(value.toString());
                    if (cmp * dir > 0) { pos = i; if (dir > 0) break; }
                }
            } else pos = dir > 0 ? 0 : choices.size()-1;
            if (!isPro && "button_style".equals(key)) {
                // Preserve the original directional-key cycle for a Free TV.
                while (Style.proButton(choices.get(pos))) pos = Math.floorMod(pos + dir, choices.size());
            }
            save.accept(choices.get(pos));
        };
        row.setOnKeyListener((v,k,e) -> {
            if (choices == null) {
                if (k == KeyEvent.KEYCODE_DPAD_LEFT) {
                    if (e.getAction() == KeyEvent.ACTION_DOWN) tabs.get(section).requestFocus();
                    return true;
                }
                return false;
            }
            if (k != KeyEvent.KEYCODE_DPAD_LEFT && k != KeyEvent.KEYCODE_DPAD_RIGHT) return false;
            if (e.getAction() == KeyEvent.ACTION_DOWN) act(() -> step.accept(k == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1));
            return true;
        });
        row.setOnClickListener(v -> act(() -> {
            List<Integer> stops = SettingsModel.artworkStops(key, value);
            if (!stops.isEmpty()) {
                String[] names = new String[stops.size()];
                for (int i = 0; i < names.length; i++) names[i] = SettingsModel.fieldValue(key, stops.get(i));
                showStyledListDialog(title, names, null, stops.indexOf(value),
                        which -> act(() -> save.accept(stops.get(which))));
                return;
            }
            if ("button_style".equals(key) && choices != null) {
                String[] names = new String[choices.size()];
                boolean[] flags = new boolean[choices.size()];
                for (int i = 0; i < choices.size(); i++) {
                    names[i] = label((String)choices.get(i));
                    flags[i] = !isPro && Style.proButton(choices.get(i));
                }
                showStyledListDialog(title, names, flags, choices.indexOf(value),
                        which -> act(() -> save.accept(choices.get(which))));
                return;
            }
            if ("sound".equals(key)) {
                String current = String.valueOf(value);
                String[] names = new String[]{"None", "Chime", "Custom clip\u2026"};
                int selected = "chime".equals(current) ? 1 : current.startsWith("clip:") ? 2 : 0;
                showStyledListDialog(title, names, null, selected, which -> act(() -> {
                    if (which == 0) save.accept("none");
                    else if (which == 1) save.accept("chime");
                    else edit(title, current.startsWith("clip:") ? current : "clip:", false, save::accept);
                }));
                return;
            }
            if ((key.startsWith("clock_") && !key.equals("clock_enabled") && !key.equals("clock_visibility")) || key.equals("chip_shape")
                    || key.equals("icon") || key.equals("icon_color")) {
                appearancePicker(key, title, value, choices, save);
                return;
            }
            if (choices != null && !key.endsWith("_color")) { step.accept(1); return; }
            edit(title, String.valueOf(value), false, raw -> {
                if (value instanceof Number) {
                    try { save.accept(Integer.valueOf(raw)); }
                    catch (NumberFormatException invalid) { feedback("Enter a whole number"); }
                } else save.accept(raw);
            });
        }));
    }

    private void appearancePicker(String key, String title, Object value, List<Object> options, Consumer<Object> save) {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(sh(.004f), sh(.006f), sh(.004f), sh(.006f));
        ChipBar sample = new ChipBar(this);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-1, -2);
        slp.bottomMargin = sh(.016f);
        panel.addView(sample, slp);
        boolean custom = key.equals("icon") || key.endsWith("_color");
        EditText input = custom ? new EditText(this) : null;
        android.widget.Spinner picker = custom ? null : new android.widget.Spinner(this);
        TextView hint = new TextView(this);
        hint.setTextColor(0xffef9a9a);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh(.0185f));
        hint.setLineSpacing(0f, 1.2f);
        if (custom) {
            input.setSingleLine();
            input.setTextColor(TEXT);
            input.setHintTextColor(SUBTLE);
            input.setTextSize(TypedValue.COMPLEX_UNIT_PX, sh(.023f));
            input.setBackground(shapeStroke(0xff0e141d, BLUE));
            input.setPadding(sh(.018f), sh(.014f), sh(.018f), sh(.014f));
            input.setText(value.toString());
            input.setSelectAllOnFocus(true);
            input.setHint(key.equals("icon") ? "mdi:doorbell" : "#RRGGBB or #AARRGGBB");
            panel.addView(input, new LinearLayout.LayoutParams(-1, -2));
        } else {
            android.widget.ArrayAdapter<Object> adapter = new android.widget.ArrayAdapter<>(this,
                    android.R.layout.simple_spinner_dropdown_item, options);
            picker.setAdapter(adapter);
            picker.setSelection(Math.max(0, options.indexOf(value)));
            panel.addView(picker, new LinearLayout.LayoutParams(-1, -2));
        }
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(-1, -2);
        hlp.topMargin = sh(.010f);
        panel.addView(hint, hlp);

        java.util.function.Supplier<Object> selected = () -> custom ? input.getText().toString() : picker.getSelectedItem();
        LinearLayout card = dialogCard(title, false, panel);
        LinearLayout btnRow = dialogButtonRow(card);
        final Dialog[] holder = new Dialog[1];
        dialogSecondaryButton(btnRow, getString(R.string.cancel), sh(.014f), () -> {
            if (holder[0] != null) holder[0].dismiss();
        });
        final LinearLayout[] saveBtnRef = new LinearLayout[1];
        LinearLayout saveBtn = accentCtaButton(btnRow, null, getString(R.string.save), false, () -> {
            if (saveBtnRef[0] != null && !saveBtnRef[0].isEnabled()) return;
            if (holder[0] != null) holder[0].dismiss();
            save.accept(selected.get());
        });
        saveBtn.setLayoutParams(new LinearLayout.LayoutParams(-2, sh(.054f)));
        saveBtnRef[0] = saveBtn;

        Runnable preview = () -> {
            Object next = selected.get();
            Map<String,Object> display = new LinkedHashMap<>(service.settings().display());
            Map<String,Object> style = Json.fields();
            String icon = "mdi:doorbell";
            if (key.startsWith("clock_")) display.put(key, next);
            else if (key.equals("icon")) icon = next.toString();
            else style.put(key, next);
            boolean valid = true;
            try {
                Style.icon(icon, "icon");
                if (key.endsWith("_color") && !Style.validColor(next)
                        && !(key.equals("icon_color") && "auto".equals(next))) valid = false;
            } catch (Settings.Invalid invalid) { valid = false; }
            saveBtn.setEnabled(valid);
            saveBtn.setClickable(valid);
            saveBtn.setFocusable(valid);
            saveBtn.setAlpha(valid ? 1f : 0.4f);
            hint.setText(valid ? "" : key.equals("icon") ? "Enter a built-in icon or a supported mdi:name." : "Use #RRGGBB or #AARRGGBB with alpha first.");
            sample.setVisibility(valid ? View.VISIBLE : View.INVISIBLE);
            if (!valid) return;
            ChipLayout.Group group = new ChipLayout.Group();
            boolean round = "circle".equals(style.get("chip_shape"));
            group.visible.add(Json.fields("id","sample","text",round ? "" : "Front porch","icon",icon,
                    "color","#FFFFFF","look",editingLook,"style",style));
            sample.render(group, service.settings(), null, new ChipPulse(), sh(1f),
                    getResources().getDisplayMetrics().widthPixels / 2, key.startsWith("clock_") ? display : null);
        };

        Dialog dialog = createFramelessDialog(card);
        holder[0] = dialog;
        View focusTarget = custom ? input : picker;
        int width = Math.round(getResources().getDisplayMetrics().widthPixels * .46f);
        presentFramelessDialog(dialog, width, focusTarget);
        focusTarget.post(focusTarget::requestFocus);
        if (custom) input.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            public void onTextChanged(CharSequence s, int start, int before, int count) { preview.run(); }
            public void afterTextChanged(android.text.Editable s) { }
        });
        else picker.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            public void onNothingSelected(android.widget.AdapterView<?> parent) { }
            public void onItemSelected(android.widget.AdapterView<?> parent, View v, int position, long id) { preview.run(); }
        });
        preview.run();
    }

    private static List<Object> choices(String key, Object value) {
        List<Object> list = new ArrayList<>();
        if (value instanceof Boolean) return Arrays.asList(false, true);
        if (Style.CHIP_FOCUS_DEFAULTS.containsKey(key)) {
            if (key.endsWith("_color") || key.endsWith("_background")) {
                list.addAll(Arrays.asList(COLORS.split(" ")));
                for (Object candidate : new Object[]{Style.CHIP_FOCUS_DEFAULTS.get(key), value})
                    if (!list.contains(candidate)) list.add(candidate);
                return list;
            }
            if (key.equals("chip_tooltip_size")) return Arrays.asList("small", "medium", "large");
            key = key.equals("chip_tooltip_padding") ? "button_spacing" : key.substring("chip_tooltip_".length());
        }
        String words;
        switch (key) {
            case "placement": words = "top_left top top_right left center right bottom_left bottom bottom_right fullscreen"; break;
            case "clock_placement": case "chip_placement": words = "top_left top top_right bottom_left bottom bottom_right"; break;
            case "size": words = "small medium large full"; break;
            case "width":
                list.addAll(Arrays.asList("auto", 25, 33, 50, 66, 75));
                if (!list.contains(value)) list.add(value);
                return list;
            case "text_size": words = "small medium large xlarge"; break;
            case "corner": words = "none small medium large pill"; break;
            case "border": case "button_border": words = LookFields.BORDERS; break;
            case "shadow": words = "none soft strong"; break;
            case "glow": words = "none accent border"; break;
            case "accent_style": words = "bar badge dot underline none"; break;
            case "button_style": words = Style.BUTTON_STYLES; break;
            case "focus_ring": words = Style.FOCUS_RINGS; break;
            case "clock_stroke": words = "none thin thick"; break;
            case "clock_shadow": words = "none soft strong"; break;
            case "clock_size": words = "small medium large xlarge huge"; break;
            case "clock_font": case "font":
                // Built-ins, then the TV's own families; a Google Font set from Home Assistant stays selectable.
                list.addAll(Arrays.asList(FontNames.BUILTIN.split(" ")));
                for (String family : FontNames.systemFamilies()) list.add("system:" + family);
                if (value instanceof String && !list.contains(value)) list.add(value);
                return list;
            case "clock_weight": case "font_weight": words = FontNames.WEIGHTS; break;
            case "clock_visibility": case "chip_visibility": words = "always with_cards on_demand"; break;
            case "video_decoder": words = "auto hardware software"; break;
            case "hud_close_visibility": words = "always briefly never"; break;
            case "hud_on_card": words = "pause keep close"; break;
            case "clock_format": words = "system 12h 24h"; break;
            case "clock_date": words = "none short full"; break;
            case "chip_layout": words = "row column grid look radial paged"; break;
            case "hud_idle_timeout":
                list.addAll(Arrays.asList(0, 15, 30, 60, 120, 300));
                if (value instanceof Integer && !list.contains(value)) list.add(value);
                return list;
            case "chip_shape": words = "auto pill rounded rectangle circle"; break;
            case "chip_size": words = "small medium large"; break;
            case "effect_color": case "effect_highlight_color":
            case "motif_color": case "motif_secondary_color": case "motif_surface_color":
            case "pattern_color": case "stripe_color":
            case "button_border_color": case "button_focus_border_color":
            case "icon_color": case "live_badge_color": words = "auto " + COLORS; break;
            case "clock_color": case "tint_color": case "backdrop_color": case "title_color": case "text_color": words = COLORS; break;
            case "backdrop_opacity": case "tint_opacity":
                for (int i=0; i<=60; i+=5) list.add(i);
                return list;
            case "button_shape": words = "square rounded pill"; break;
            case "button_spacing": case "padding": case "chip_padding": case "chip_gap": words = "compact normal roomy"; break;
            case "camera_header": words = "bar overlay brief none"; break;
            case "live_badge": words = "show dot dot_live hide"; break;
            case "camera_buttons": words = "always on_focus floating"; break;
            case "camera_icon_buttons": words = "bottom_end bottom_start top_end bar"; break;
            case "wall_labels": words = "show top hide"; break;
            case "media_fit": words = "fit crop"; break;
            case "image_position": words = "bottom left right"; break;
            case "text_align": words = "start center"; break;
            case "progress_bar": words = "none bottom"; break;
            case "blur": words = "none soft strong"; break;
            case "background_effect": words = SurfaceDetails.EFFECTS; break;
            case "motif": words = Style.MOTIF_CHOICES; break;
            case "motif_motion": words = "auto still normal"; break;
            case "motif_navigation": words = "default look radial paged"; break;
            case "effect_motion": words = SurfaceDetails.MOTION; break;
            case "pattern_mode": words = "repeat single"; break;
            case "effect_x": case "effect_y": case "pattern_x": case "pattern_y":
                for (int i=-1; i<=100; i++) list.add(i);
                return list;
            case "effect_scale": case "pattern_scale":
                for (int i=40; i<=600; i+=10) list.add(i);
                return list;
            case "effect_strength":
                for (int i=20; i<=100; i+=10) list.add(i);
                return list;
            case "pattern": words = SurfaceDetails.PATTERNS; break;
            case "pattern_spacing": words = SurfaceDetails.SPACING; break;
            case "pattern_opacity":
                for (int i=5; i<=35; i+=5) list.add(i);
                return list;
            case "stripe": words = SurfaceDetails.SIDES; break;
            case "stripe_width": words = SurfaceDetails.WIDTHS; break;
            case "surface": words = "flat tinted gradient sweep radial"; break;
            case "frame_accent": words = "none brackets"; break;
            case "edge_glow": words = "none top edges frame"; break;
            case "label": words = "none category"; break;
            case "max_lines":
                for (int i=0; i<=10; i++) list.add(i);
                return list;
            case "chip_max_visible":
                for (int i=1; i<=10; i++) list.add(i);
                return list;
            case "button_background": case "button_text_color": case "button_focus_background": case "button_focus_text_color":
                words = COLORS + " #303744 #111827 #303A46 #DCE3EA #526579 #F3F6F8 #99111827 #66FFFFFF"; break;
            case "title_weight": words = "bold normal"; break;
            case "accent": case "background": case "border_color": words = COLORS; break;
            case "icon": words = "none info bell door camera alarm warning home media megaphone person package tv timer check"; break;
            case "stacking": words = "replace queue stack"; break;
            case "sound": words = "none chime"; break;
            case "video_sound": words = "off on"; break;
            case "audio_focus": words = "none duck pause"; break;
            case "over_playback": words = "show skip"; break;
            case "night": words = "normal dim hide"; break;
            case "focus": words = "auto never"; break;
            case "animation": words = "slide fade none"; break;
            case "speaker_at_night": words = "urgent always never"; break;
            case "opacity": case "sound_volume": case "volume_tv": case "volume_speaker": case "camera_icon_opacity":
                for (int i=0; i<=100; i+=5) list.add(i);
                return list;
            case "max_visible":
                for (int i=1; i<=6; i++) list.add(i);
                return list;
            case "duration":
                list.add(0);
                for (int i=3; i<=3600; i += i < 10 ? 1 : i < 60 ? 5 : 30) list.add(i);
                return list;
            case "night_start": case "night_end":
                for (int i=0; i<1440; i+=30) list.add(String.format(Locale.ROOT, "%02d:%02d", i/60, i%60));
                return list;
            default: return null;
        }
        list.addAll(Arrays.asList(words.split(" ")));
        return list;
    }
}
