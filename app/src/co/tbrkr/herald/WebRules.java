package co.tbrkr.herald;

import java.util.Locale;
import java.util.Map;

/** The web card rules every receiver shares (tests/fixtures/web_card_r1.json). */
final class WebRules {
    enum Step { STAY, MOVE, BLOCK }

    static final int[] MEASURE_AT_MS = {100, 400, 1000, 2000, 3000, 5000, 8000, 12000, 20000, 30000};

    static final String HEIGHT_SCRIPT =
            "(function(){var b=document.body,e=document.documentElement;if(!b||!e)return 0;"
            + "var h=Math.max(b.scrollHeight,e.scrollHeight);"
            + "var c=b.lastElementChild;"
            + "if(c){var r=c.getBoundingClientRect();var pb=parseFloat(getComputedStyle(b).paddingBottom)||0;"
            + "if(r.bottom>0){var content=Math.ceil(r.bottom+pb);"
            + "h=(h<=window.innerHeight+2)?content:Math.max(h,content);}}"
            + "return Math.ceil(h);})()";

    private static final Cidr[] PRIVATE = {
            Cidr.parse("0.0.0.0/8"), Cidr.parse("10.0.0.0/8"), Cidr.parse("172.16.0.0/12"), Cidr.parse("192.168.0.0/16"),
            Cidr.parse("127.0.0.0/8"), Cidr.parse("169.254.0.0/16"), Cidr.parse("100.64.0.0/10"),
            Cidr.parse("::/128"), Cidr.parse("::1/128"), Cidr.parse("::ffff:0:0/96"), Cidr.parse("fc00::/7"), Cidr.parse("fe80::/10")};
    private static final String[] PRIVATE_NAMES = {".local", ".lan", ".home", ".internal", ".home.arpa"};

    /** {scheme, host, port} of an http(s) address, or null. URI refuses addresses browsers accept, such as ?q={a}. */
    private static String[] origin(String url) {
        if (url == null) return null;
        int colon = url.indexOf("://");
        String scheme = colon < 0 ? "" : url.substring(0, colon).toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) return null;
        String rest = url.substring(colon + 3).split("[/\\\\?#]", 2)[0];
        String host = rest.substring(rest.lastIndexOf('@') + 1), port = "https".equals(scheme) ? "443" : "80";
        int at = host.lastIndexOf(':');
        if (at > host.lastIndexOf(']')) {
            if (at + 1 < host.length()) port = host.substring(at + 1);
            host = host.substring(0, at);
        }
        if (host.isEmpty() || !port.matches("[0-9]{1,5}")) return null;
        return new String[]{scheme, host.toLowerCase(Locale.ROOT), port};
    }

    /** The host for a message, without its port; "" when the address has none. */
    static String host(String url) {
        String[] o = origin(url);
        return o == null ? "" : o[1];
    }

    private static boolean privateHost(String host) {
        String name = host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
        if (name.startsWith("[") && name.endsWith("]")) name = name.substring(1, name.length() - 1);
        for (Cidr net : PRIVATE) if (net.matches(name)) return true;
        if (name.contains(":")) return false;
        for (String end : PRIVATE_NAMES) if (name.endsWith(end)) return true;
        return name.indexOf('.') < 0;
    }

    /** Whether the page on site may go to target; first: until the first page has loaded. */
    static Step navigate(String site, String target, boolean first) {
        if ("about:blank".equals(target)) return Step.STAY;
        String[] a = origin(site), b = origin(target);
        if (a == null || b == null) return Step.BLOCK;
        if (java.util.Arrays.equals(a, b)) return Step.STAY;
        if ("https".equals(a[0]) && "http".equals(b[0]) || privateHost(b[1]) && !privateHost(a[1])) return Step.BLOCK;
        boolean upgrade = a[1].equals(b[1]) && "http".equals(a[0]) && "https".equals(b[0]);
        return first || upgrade ? Step.MOVE : Step.BLOCK;
    }

    /** Screen pixels for one CSS pixel: every TV is 960 CSS pixels wide at zoom 100. */
    static double scale(int screenWidth, int zoom) { return screenWidth / 960d * zoom / 100; }

    static int startHeight(int raw, int screenHeight) {
        return Math.max(120, Math.min((int) (screenHeight * .78), (int) Math.round((raw == 0 ? 320 : raw) * screenHeight / 1080d)));
    }

    /** The box height for a page css pixels tall, or now when it should stay. */
    static int measuredHeight(double css, double scale, int screenHeight, int now) {
        if (!(css > 10)) return now;
        int min = Math.max(120, (int) Math.round(120 * screenHeight / 1080d));
        int target = Math.max(min, Math.min((int) Math.round(screenHeight * .72), (int) Math.ceil(css * scale)));
        return Math.abs(target - now) >= 6 ? target : now;
    }

    /** Whether a changed card needs its page loaded again. */
    static boolean reloads(Map<String, Object> old, Map<String, Object> next) {
        for (String key : new String[]{"url", "zoom", "interactive"})
            if (!old.get(key).equals(next.get(key))) return true;
        return autoHeight(old) != autoHeight(next);
    }

    static boolean autoHeight(Map<String, Object> web) { return ((Number) web.get("height")).intValue() == 0; }

    static String message(String result, int status, String host) {
        switch (result) {
            case "loading": return "Loading…";
            case "unreachable": return "Can’t reach " + host;
            case "certificate": return host + " has a certificate this TV doesn’t trust";
            case "status": return status == 401 || status == 403 ? host + " needs a sign-in"
                    : "This page didn’t load (" + status + ")";
            case "moved": return "This page moved to another site";
            case "paused": return "Paused while another page is open";
            case "crashed": return "This page stopped";
            case "unsupported": return "This TV can’t show web pages";
            default: throw new IllegalArgumentException(result);
        }
    }

    /** The position of the web card that arrived last, or -1. */
    static long live(Iterable<Long> positions) {
        long last = -1;
        for (long position : positions) last = Math.max(last, position);
        return last;
    }
}
