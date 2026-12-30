package co.tbrkr.herald.remote;

import co.tbrkr.herald.Json;
import co.tbrkr.herald.KeyPolicy;
import co.tbrkr.herald.RemoteBridgeContract;
import co.tbrkr.herald.RemoteKeys;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * Compiles from the add-on's package (co.tbrkr.herald.remote) and uses the main shared symbols the
 * Herald Remote Keys add-on needs, so one that is not public fails here; the add-on's own compile covers the rest.
 * PLAN-20261215-remote-keys-addon T01.
 */
public final class BridgeContractImportTest {
    private BridgeContractImportTest() {}

    public static void run() {
        keys();
        gestures();
        policy();
        contract();
        System.out.println("PASS foreign-package remote bridge contract: co.tbrkr.herald.remote compiles against"
                + " the public KeyPolicy, RemoteKeys, Json and RemoteBridgeContract surface");
    }

    private static void keys() {
        String text = "[{\"id\":\"red\",\"name\":\"Red\",\"key_code\":183,\"device\":\"abc123\",\"device_name\":\"G20\","
                + "\"press\":\"hud\",\"hold\":\"event\",\"double\":\"none\",\"keep_normal\":true},"
                + "{\"id\":\"blue\",\"name\":\"Blue\",\"key_code\":186,\"device\":null,\"device_name\":null,"
                + "\"press\":\"none\",\"hold\":\"none\",\"double\":\"monitor\",\"keep_normal\":false}]";
        Object parsed = Json.parseValue(text);
        List<RemoteKeys.Mapping> keys = RemoteKeys.parse(parsed);
        eq(2, keys.size(), "parsed keys");
        RemoteKeys.Mapping red = keys.get(0);
        eq("red|Red|183|abc123|G20|hud|event|none|true",
                red.id + "|" + red.name + "|" + red.keyCode + "|" + red.device + "|" + red.deviceName + "|"
                        + red.press + "|" + red.hold + "|" + red.dbl + "|" + red.keepNormal, "public mapping fields");
        eq("hud", red.actionFor("single_press"), "press action");
        eq("event", red.actionFor("long_press_start"), "hold action");
        eq("event", red.actionFor("long_press_end"), "hold end action");
        eq("none", red.actionFor("multi_press"), "no double action");
        eq(2, red.actions(), "two actions");
        eq(true, red.has("event"), "has event");
        eq(false, red.has("monitor"), "no monitor");
        eq(text, Json.stringify(RemoteKeys.toJson(keys)), "round trip");
        eq("red", RemoteKeys.match(keys, 183, "abc123").id, "device match");
        eq(null, RemoteKeys.match(keys, 183, "other"), "other device");
        eq("blue", RemoteKeys.match(keys, 186, null).id, "any remote");
        eq(true, RemoteKeys.learnable(183), "learnable");
        eq(false, RemoteKeys.learnable(3), "Home is reserved");
        eq(true, RemoteKeys.testNavigation(4), "Back keeps the test dialog usable");
        eq(false, RemoteKeys.testNavigation(183), "spare key is testable");
        eq("Prog Red", RemoteKeys.keyName(183, "KEYCODE_PROG_RED"), "key name");
        String field = null;
        try {
            RemoteKeys.parse(Json.parseValue("[{\"id\":\"k\",\"name\":\"K\",\"key_code\":3,\"press\":\"hud\"}]"));
        } catch (RemoteKeys.Invalid e) {
            field = e.field;
        }
        eq("keys[0].key_code", field, "public Invalid field");
        Map<String, Object> fields = Json.fields("ok", true, "key_code", 183);
        eq("{\"ok\":true,\"key_code\":183}", Json.stringify(fields), "fields");
    }

    private static void gestures() {
        RemoteKeys.KeyGesture g = new RemoteKeys.KeyGesture(true, true, 500, 300);
        eq(null, g.down(1000), "down");
        eq(true, g.held(), "held");
        eq(1500L, g.nextTimer(), "hold timer");
        eq("long_press_start", g.timer(1500), "hold starts");
        eq("long_press_end", g.up(2000), "hold ends");
        eq(false, g.held(), "released");
        eq(null, g.down(3000), "first press");
        eq(null, g.up(3050), "waits for a second press");
        eq(null, g.down(3200), "double press still cancelable");
        eq("multi_press", g.up(3250), "second up");
    }

    private static void policy() {
        eq(true, KeyPolicy.shortcutSupported(2, 29, m -> false), "Hold Back below API 30 needs no system-action list");
        eq(false, KeyPolicy.shortcutSupported(3, 32, m -> true), "Hold OK needs API 33");
        eq(true, KeyPolicy.shortcutSupported(3, 33, m -> true), "Hold OK listed on API 33");
        eq("hold_back", KeyPolicy.shortcutModeKey(2), "mode key");
        String pkg = RemoteBridgeContract.ADDON_PACKAGE;
        eq(true, KeyPolicy.shortcutListed("co.tbrkr.herald.remote/.RemoteKeysService", pkg, "RemoteKeysService"), "short form");
        eq(true, KeyPolicy.shortcutListed("a/.B:co.tbrkr.herald.remote/co.tbrkr.herald.remote.RemoteKeysService",
                pkg, "RemoteKeysService"), "full form after another service");
        eq(false, KeyPolicy.shortcutListed("co.tbrkr.herald/.MonitorShortcut", pkg, "RemoteKeysService"), "built-in is not the add-on");
        eq(true, KeyPolicy.shortcutListed("co.tbrkr.herald/.MonitorShortcut", RemoteBridgeContract.HERALD_PACKAGE), "2-arg form");
        eq(2L, KeyPolicy.volumeRepeat(0, 450, 400, 50, false), "volume repeat");
    }

    private static void contract() {
        eq(1, RemoteBridgeContract.PROTOCOL_VERSION, "protocol");
        eq(true, RemoteBridgeContract.isAllowedGlobalAction(RemoteBridgeContract.GLOBAL_ACTION_BACK), "Back allowed");
        eq(true, RemoteBridgeContract.isAllowedGlobalAction(RemoteBridgeContract.GLOBAL_ACTION_HOME), "Home allowed");
        eq(false, RemoteBridgeContract.isAllowedGlobalAction(3), "Recents refused");
        eq(true, RemoteBridgeContract.isValidTriggerGesture("multi_press"), "gesture");
        eq(false, RemoteBridgeContract.isValidTriggerGesture("swipe"), "unknown gesture");
        eq(true, RemoteBridgeContract.isValidTriggerAction("event"), "action");
        eq(false, RemoteBridgeContract.isValidTriggerAction("none"), "none is no trigger");
        eq(true, RemoteBridgeContract.isValidInactiveReason(RemoteBridgeContract.REASON_BUILTIN_ACTIVE), "reason");
        eq(false, RemoteBridgeContract.isValidInactiveReason("paused"), "unknown reason");
        eq(4, RemoteBridgeContract.modeBit(2), "Hold Back bit");
        eq(true, RemoteBridgeContract.modeSupported(RemoteBridgeContract.modeBit(0) | RemoteBridgeContract.modeBit(2), 2), "mask");
        eq(false, RemoteBridgeContract.modeSupported(0xff, 4), "unknown mode");
        eq(true, RemoteBridgeContract.isValidKeysJson("[]"), "empty list");
        eq(false, RemoteBridgeContract.isValidKeysJson(null), "null");
        eq(false, RemoteBridgeContract.isValidKeysJson("[{\"id\":\"k\"}]"), "bad key");
        // "€" is 3 UTF-8 bytes in one char: the limit counts bytes, never chars.
        String head = "[{\"id\":\"k\",\"name\":\"€€€\",\"key_code\":183,\"press\":\"hud\"}]";
        int headBytes = head.getBytes(StandardCharsets.UTF_8).length;
        StringBuilder exact = new StringBuilder(head);
        for (int i = headBytes; i < RemoteBridgeContract.MAX_KEYS_JSON_BYTES; i++) exact.append(' ');
        eq(RemoteBridgeContract.MAX_KEYS_JSON_BYTES, exact.toString().getBytes(StandardCharsets.UTF_8).length, "16384 bytes");
        eq(true, RemoteBridgeContract.isValidKeysJson(exact.toString()), "16384 UTF-8 bytes accepted");
        String over = exact + " ";
        eq(true, over.length() < RemoteBridgeContract.MAX_KEYS_JSON_BYTES, "fewer chars than the byte limit");
        eq(false, RemoteBridgeContract.isValidKeysJson(over), "16385 UTF-8 bytes refused");
    }

    private static void eq(Object want, Object got, String what) {
        if (want == null ? got != null : !want.equals(got))
            throw new AssertionError(what + ": want [" + want + "] got [" + got + "]");
    }
}
