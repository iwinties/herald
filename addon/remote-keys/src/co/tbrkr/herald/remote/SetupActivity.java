package co.tbrkr.herald.remote;

import android.app.Activity;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import co.tbrkr.herald.KeyPolicy;

import static co.tbrkr.herald.RemoteBridgeContract.*;

/**
 * Herald Remote Keys' only screen: says what the add-on needs next and offers that one step,
 * operable with a D-pad. Accessibility is never opened before the AccessibilityService API
 * disclosure is accepted, and a service already turned on (over ADB, for example) stays dormant
 * until it is: this screen then shows the disclosure and its consent choice instead of reporting the
 * add-on on. Plain Android views; no network. PLAN-20261215-remote-keys-addon T04 and review fixes.
 *
 * Its preferences (RemoteKeysService.PREFS) hold three flags: consent_accepted, settings_opened and
 * settings_unavailable.
 */
public final class SetupActivity extends Activity {
    /** Set when the disclosure sent the user to Accessibility settings; cleared once the service is on. */
    private static final String SETTINGS_OPENED = "settings_opened";
    /** Set when this TV has no Accessibility settings screen to open. */
    private static final String SETTINGS_UNAVAILABLE = "settings_unavailable";
    private static final String PRIVACY_URL = "https://herald.tbrkr.co/privacy";
    private static final String SERVICE = "RemoteKeysService";

    private static final int INK = Color.rgb(0x1E, 0x2A, 0x38);
    private static final int PANEL = Color.rgb(0x26, 0x35, 0x46);
    private static final int ACCENT = Color.rgb(0x2E, 0xC4, 0xB6);
    private static final int TEXT = Color.WHITE;
    private static final int MUTED = Color.rgb(0xB8, 0xC4, 0xD2);

    // The ten states this screen can be in.
    static final String HERALD_MISSING = "herald_missing";
    static final String SIGNATURE_MISMATCH = "signature_mismatch";
    static final String HERALD_STOPPED = "herald_stopped";
    static final String ACCESSIBILITY_OFF = "accessibility_off";
    /** Accessibility is on but the disclosure was never accepted: the service is dormant. */
    static final String CONSENT_REQUIRED = "consent_required";
    static final String BRIDGE_WAITING = "bridge_waiting";
    static final String INCOMPATIBLE = "incompatible";
    static final String BUILTIN_ACTIVE = "builtin_active";
    static final String ACTIVE = "active";
    static final String RESTRICTED = "restricted";

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            render();
            main.postDelayed(this, 1000);
        }
    };
    private SharedPreferences prefs;
    private TextView heading, body, detail;
    private LinearLayout actions;
    private String shown;
    private Dialog dialog;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        prefs = getSharedPreferences(RemoteKeysService.PREFS, MODE_PRIVATE);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(INK);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(dp(56), dp(40), dp(56), dp(32));
        FrameLayout.LayoutParams columnSize = new FrameLayout.LayoutParams(dp(760), ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER);
        root.addView(column, columnSize);

        LinearLayout title = new LinearLayout(this);
        title.setOrientation(LinearLayout.HORIZONTAL);
        title.setGravity(Gravity.CENTER_VERTICAL);
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.icon);
        title.addView(icon, new LinearLayout.LayoutParams(dp(64), dp(64)));
        TextView name = text(getString(R.string.app_name), 28, TEXT);
        name.setPadding(dp(20), 0, 0, 0);
        title.addView(name);
        column.addView(title);

        heading = text("", 22, ACCENT);
        heading.setPadding(0, dp(28), 0, dp(8));
        column.addView(heading);
        body = text("", 17, TEXT);
        body.setLineSpacing(0, 1.15f);
        column.addView(body);
        detail = text("", 14, MUTED);
        detail.setPadding(0, dp(10), 0, 0);
        column.addView(detail);
        actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setPadding(0, dp(28), 0, 0);
        column.addView(actions);
        setContentView(root);
    }

    @Override protected void onResume() {
        super.onResume();
        RemoteKeysService.requestReconnect();
        shown = null;
        main.removeCallbacks(tick);
        tick.run();
    }

    @Override protected void onPause() {
        main.removeCallbacks(tick);
        super.onPause();
    }

    @Override protected void onDestroy() {
        if (dialog != null) dialog.dismiss();
        dialog = null;
        super.onDestroy();
    }

    // ---- State ----

    private boolean heraldInstalled() {
        try {
            getPackageManager().getPackageInfo(HERALD_PACKAGE, 0);
            return true;
        } catch (PackageManager.NameNotFoundException | RuntimeException absent) {
            return false;
        }
    }

    private boolean sameSigner() {
        try {
            return getPackageManager().checkSignatures(getPackageName(), HERALD_PACKAGE) == PackageManager.SIGNATURE_MATCH;
        } catch (RuntimeException unknown) {
            return false;
        }
    }

    private boolean serviceEnabled() {
        try {
            return KeyPolicy.shortcutListed(Settings.Secure.getString(getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), getPackageName(), SERVICE);
        } catch (RuntimeException unreadable) {
            return false;
        }
    }

    private boolean fireTv() {
        return getPackageManager().hasSystemFeature("amazon.hardware.fire_tv");
    }

    /** Where setup stands now, checked in the order a user has to fix things. */
    private String state(RemoteKeysService.Status status) {
        if (!heraldInstalled()) return HERALD_MISSING;
        if (!sameSigner()) return SIGNATURE_MISMATCH;
        if (checkSelfPermission(PERMISSION_BRIDGE) != PackageManager.PERMISSION_GRANTED) return INCOMPATIBLE;
        if (!serviceEnabled()) {
            boolean triedSettings = prefs.getBoolean(SETTINGS_OPENED, false);
            return fireTv() || triedSettings || prefs.getBoolean(SETTINGS_UNAVAILABLE, false) ? RESTRICTED : ACCESSIBILITY_OFF;
        }
        if (prefs.getBoolean(SETTINGS_OPENED, false)) prefs.edit().remove(SETTINGS_OPENED).apply();
        // On without the disclosure accepted (ADB, or before this check existed): dormant until the user agrees.
        if (!RemoteKeysService.consentAccepted(this)) return CONSENT_REQUIRED;
        if (RemoteKeysService.BRIDGE_INCOMPATIBLE.equals(status.bridge)
                || RemoteKeysService.BRIDGE_PERMISSION_MISSING.equals(status.bridge)) return INCOMPATIBLE;
        if (!RemoteKeysService.BRIDGE_CONNECTED.equals(status.bridge) || status.inactiveReason == null) return BRIDGE_WAITING;
        if (REASON_STOPPED.equals(status.inactiveReason)) return HERALD_STOPPED;
        if (REASON_BUILTIN_ACTIVE.equals(status.inactiveReason)) return BUILTIN_ACTIVE;
        return ACTIVE;
    }

    private void render() {
        RemoteKeysService.Status status = RemoteKeysService.bridgeStatus();
        String state = state(status);
        String info = "";
        switch (state) {
            case HERALD_MISSING:
                show(state, "Install Herald first",
                        "Herald Remote Keys adds remote shortcuts to the Herald app. Install Herald on this TV from "
                                + "Google Play or from Herald's GitHub releases, then open Herald Remote Keys again.");
                break;
            case SIGNATURE_MISMATCH:
                show(state, "Herald comes from a different source",
                        "This Herald and Herald Remote Keys were installed from different places, so Android keeps "
                                + "them apart. Install both from Google Play, or both from Herald's GitHub releases.");
                break;
            case INCOMPATIBLE:
                show(state, "Update Herald and Herald Remote Keys",
                        "This Herald cannot connect to Herald Remote Keys. Install the same version of both. If Herald "
                                + "was installed after Herald Remote Keys, reinstall Herald Remote Keys so Android lets "
                                + "them connect.", "Open Herald");
                break;
            case ACCESSIBILITY_OFF:
                show(state, "Turn on Herald Remote Keys",
                        "Herald Remote Keys needs Android's Accessibility permission to notice the remote buttons you "
                                + "set up in Herald while other apps are open. Every other button works as usual.",
                        "Enable Remote Keys");
                break;
            case RESTRICTED:
                String component = getPackageName() + "/." + SERVICE;
                show(state, "Android did not turn it on",
                        "If Android said the setting is restricted, open Settings > Apps > Herald Remote Keys, choose "
                                + "Allow restricted settings, then choose Enable Remote Keys again. On Fire TV, or a TV "
                                + "without that switch, use a computer with ADB and keep the services already on:\n"
                                + "1. adb shell settings get secure enabled_accessibility_services\n"
                                + "2. If that printed null or nothing: adb shell settings put secure "
                                + "enabled_accessibility_services " + component + "\n"
                                + "   Otherwise put back what it printed, without null or an earlier " + component
                                + " entry, with :" + component + " added at the end.\n"
                                + "3. adb shell settings put secure accessibility_enabled 1\n"
                                + "Then open Herald Remote Keys again.",
                        "Enable Remote Keys");
                break;
            case CONSENT_REQUIRED:
                show(state, "Agree before Remote Keys starts",
                        "Accessibility is on for Herald Remote Keys, but it stays idle and lets every button through "
                                + "until you read how it uses the AccessibilityService API and agree.",
                        "Review and agree");
                break;
            case BRIDGE_WAITING:
                show(state, "Connecting to Herald",
                        "Accessibility is on. Herald Remote Keys is waiting for Herald; open Herald once if this "
                                + "does not change in a few seconds.", "Try again", "Open Herald");
                break;
            case HERALD_STOPPED:
                show(state, "Herald is not running",
                        "Herald Remote Keys is connected, but Herald is stopped. Open Herald and turn receiving on; "
                                + "your remote shortcut works again as soon as it runs.", "Open Herald");
                break;
            case BUILTIN_ACTIVE:
                show(state, "Herald's own shortcut is in charge",
                        "This Herald has the remote shortcut built in, so Herald Remote Keys stays idle and no button "
                                + "acts twice. You can turn Herald Remote Keys off in Accessibility settings.",
                        "Open Herald");
                break;
            default:
                show(state, "Remote Keys is on",
                        "Connected to Herald. Choose the shortcut and learned keys in Herald's Settings, under "
                                + "Display \u2192 More options.",
                        "Open Herald");
                info = (status.filtering ? "Listening for your keys" : "Idle until a shortcut can act")
                        + " · " + status.keys + (status.keys == 1 ? " learned key" : " learned keys");
                break;
        }
        detail.setText(info);
        detail.setVisibility(info.isEmpty() ? View.GONE : View.VISIBLE);
    }

    /** Updates the text; rebuilds the buttons only when the state changes so focus stays put. */
    private void show(String state, String title, String text, String... primary) {
        heading.setText(title);
        body.setText(text);
        if (state.equals(shown)) return;
        shown = state;
        actions.removeAllViews();
        for (String label : primary) addAction(label);
        addAction("Privacy");
        if (actions.getChildCount() > 0) actions.getChildAt(0).requestFocus();
        // The prominent disclosure comes up by itself whenever a turned-on service waits for consent.
        if (CONSENT_REQUIRED.equals(state)) showAccessibilityDisclosure(true);
    }

    private void addAction(String label) {
        Button button = button(label);
        button.setOnClickListener(v -> act(label));
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        size.setMargins(0, 0, dp(16), 0);
        actions.addView(button, size);
    }

    private void act(String label) {
        switch (label) {
            case "Enable Remote Keys": showAccessibilityDisclosure(false); break;
            case "Review and agree": showAccessibilityDisclosure(true); break;
            case "Open Herald": openHerald(); break;
            case "Try again":
                RemoteKeysService.requestReconnect();
                render();
                break;
            default: showPrivacyDialog(); break;
        }
    }

    private void openHerald() {
        PackageManager pm = getPackageManager();
        Intent launch = pm.getLeanbackLaunchIntentForPackage(HERALD_PACKAGE);
        if (launch == null) launch = pm.getLaunchIntentForPackage(HERALD_PACKAGE);
        if (launch == null) return;
        try {
            startActivity(launch);
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            // Herald was removed meanwhile; the next render says so.
        }
    }

    // ---- Dialogs ----

    /** What every disclosure says about where button events go (review finding 7). */
    static final String SHARING = "Herald Remote Keys has no internet access and communicates only with Herald on this "
            + "TV. If you assign a button to send an event, Herald shares its configured ID, name and gesture with your "
            + "full-access paired clients, including Home Assistant, and with your MQTT broker if you have enabled MQTT. "
            + "Buttons assigned to open Quick Controls or focus a monitor do not send those events.";

    /**
     * The AccessibilityService API disclosure: before Accessibility settings open, or by itself while a
     * service that is already on waits for consent (alreadyOn). Both answers look the same and "No, thanks"
     * has focus, so agreeing is always a deliberate choice. Agreeing stores consent_accepted and wakes a
     * service that is already on (RemoteKeysService.recordConsent).
     */
    void showAccessibilityDisclosure(boolean alreadyOn) {
        String text = "Herald Remote Keys uses Android's AccessibilityService API.\n\n"
                + "What it uses: the remote buttons you press while it is on. It does not read the screen, window "
                + "content or anything you type, and it keeps no record of the keys you press.\n\n"
                + "Why: when you press a button you set up in Herald (Hold Back, Hold OK, Mute or a learned key), it "
                + "tells the Herald app on this TV, which opens Quick Controls, focuses a camera monitor or sends "
                + "that button's event. Home Assistant can also ask Herald to press Home or Back. All other buttons "
                + "work as usual.\n\n"
                + "Sharing: " + SHARING + "\n\n"
                + "You can turn it off at any time in Settings > Accessibility.";
        Button no = button("No, thanks");
        Button agree = button(alreadyOn ? "Agree" : "Agree & open settings");
        no.setOnClickListener(v -> dismissDialog());
        agree.setOnClickListener(v -> {
            RemoteKeysService.recordConsent(this);
            dismissDialog();
            if (alreadyOn) {
                shown = null;
                render();
            } else {
                openAccessibilitySettings();
            }
        });
        present("Use of the AccessibilityService API", text, no, agree);
    }

    void showPrivacyDialog() {
        String text = "Herald Remote Keys has no internet permission and cannot send anything off this TV.\n\n"
                + "It uses Android's AccessibilityService API only to notice remote buttons. It never reads the "
                + "screen, window content or text, and it keeps no history of keys.\n\n"
                + "It talks only to the Herald app on this TV, over a private Android connection that both apps check "
                + "is signed by the same developer. It tells Herald which shortcut or learned key you pressed and "
                + "how (press, double press or hold), and Herald decides what happens. When Herald asks it to learn "
                + "or test a button, it sends Herald that button's key code and name and the remote's device name "
                + "and identifier.\n\n"
                + SHARING + "\n\n"
                + "On this TV it stores three settings: whether you agreed to the AccessibilityService API "
                + "disclosure, whether it sent you to Accessibility settings (cleared once the service is on), and "
                + "whether this TV has no Accessibility settings screen.\n\n"
                + "Full privacy policy: " + PRIVACY_URL;
        Button close = button("Close");
        close.setOnClickListener(v -> dismissDialog());
        present("Privacy", text, close);
    }

    private void openAccessibilitySettings() {
        try {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            prefs.edit().putBoolean(SETTINGS_OPENED, true).apply();
        } catch (ActivityNotFoundException | SecurityException missing) {
            prefs.edit().putBoolean(SETTINGS_UNAVAILABLE, true).apply();
            shown = null;
            render();
        }
    }

    /** A dark dialog: title, scrollable text and equal-width buttons; the first button has focus. */
    private void present(String title, String text, Button... buttons) {
        dismissDialog();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(32), dp(28), dp(32), dp(24));
        GradientDrawable panel = new GradientDrawable();
        panel.setColor(PANEL);
        panel.setCornerRadius(dp(12));
        box.setBackground(panel);
        TextView heading = text(title, 22, TEXT);
        heading.setPadding(0, 0, 0, dp(14));
        box.addView(heading);
        ScrollView scroll = new ScrollView(this);
        scroll.setFocusable(true); // D-pad up from the buttons scrolls a long text.
        TextView message = text(text, 16, TEXT);
        message.setLineSpacing(0, 1.12f);
        scroll.addView(message);
        box.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(20), 0, 0);
        for (int i = 0; i < buttons.length; i++) {
            LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            if (i > 0) size.setMargins(dp(16), 0, 0, 0);
            row.addView(buttons[i], size);
        }
        box.addView(row);
        Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        d.setContentView(box);
        Window window = d.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setLayout(dp(720), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        d.setOnShowListener(shownDialog -> buttons[0].requestFocus());
        d.setOnDismissListener(gone -> {
            if (dialog == d) dialog = null;
        });
        dialog = d;
        d.show();
    }

    private void dismissDialog() {
        if (dialog != null) dialog.dismiss();
        dialog = null;
    }

    // ---- Views ----

    private TextView text(String value, int sp, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        view.setTextColor(color);
        return view;
    }

    /** A focusable button: panel colour at rest, the key accent when focused. */
    private Button button(String label) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        button.setPadding(dp(24), dp(12), dp(24), dp(12));
        button.setFocusable(true);
        StateListDrawable background = new StateListDrawable();
        background.addState(new int[]{android.R.attr.state_focused}, rounded(ACCENT));
        background.addState(new int[]{android.R.attr.state_pressed}, rounded(ACCENT));
        background.addState(new int[]{}, rounded(Color.rgb(0x33, 0x45, 0x5A)));
        button.setBackground(background);
        button.setTextColor(new android.content.res.ColorStateList(
                new int[][]{{android.R.attr.state_focused}, {android.R.attr.state_pressed}, {}},
                new int[]{INK, INK, TEXT}));
        button.setStateListAnimator(null);
        return button;
    }

    private GradientDrawable rounded(int color) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(8));
        return shape;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
