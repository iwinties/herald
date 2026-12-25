package co.tbrkr.herald;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** The web card rules every receiver shares (tests/fixtures/web_card_r1.json). */
final class WebRules {
    enum Step { STAY, MOVE, BLOCK }

    static final int[] MEASURE_AT_MS = {100, 400, 1000, 2000, 3000, 5000, 8000, 12000, 20000, 30000};

    static final String HEIGHT_SCRIPT =
            "(function(){var b=document.body,e=document.documentElement;if(!b||!e)return 0;var h=Math.max(b.scrollHeight,e."
            + "scrollHeight);var g=document.createRange();g.selectNodeContents(b);var m=g.getBoundingClientRect().bottom;if(m"
            + ">0){var p=function(x,k){return parseFloat(getComputedStyle(x)[k])||0},s=p(b,'paddingBottom')+p(b,'borderBottom"
            + "Width')+p(b,'marginBottom'),c=b;while(c){c=c.lastElementChild;while(c&&!c.getClientRects().length)c=c.previous"
            + "ElementSibling;if(c)s+=Math.max(0,p(c,'marginBottom'))}var t=Math.ceil(Math.max(m,Math.min(e.getBoundingClient"
            + "Rect().bottom,m+s)));h=(h<=window.innerHeight+2)?t:Math.max(h,t);}return Math.ceil(h);})()";

    /** 1 when the page itself says that it is see-through. A page without a background says nothing: it counts on white. */
    static final String SEE_THROUGH_SCRIPT =
            "(function(){try{var d=document,e=[d.documentElement,d.body],i,j,k,r,s,"
            + "t=function(c){return /^transparent$|^rgba\\(.*,\\s*0\\)$/.test(c)};if(!e[1])return 0;"
            + "for(i=0;i<2;i++){s=getComputedStyle(e[i]);if(!t(s.backgroundColor)||s.backgroundImage!=='none')return 0}"
            + "for(i=0;i<2;i++)if(t(e[i].style.backgroundColor))return 1;"
            + "for(j=0;j<d.styleSheets.length;j++){try{r=d.styleSheets[j].cssRules}catch(x){continue}"
            + "for(k=0;r&&k<r.length;k++){s=r[k];if(s.type===1&&t(s.style.backgroundColor)"
            + "&&/(^|,)\\s*(:root|html|body)\\s*(,|$)/i.test(s.selectorText))return 1}}return 0}catch(x){return 0}})()";

    /** What a floating card has instead of a face. */
    static final Map<String, Object> FLOATING = java.util.Collections.unmodifiableMap(Json.fields("opacity", 0,
            "border", "none", "shadow", "none", "glow", "none", "accent_style", "none", "surface", "flat", "blur", "none",
            "motif", "none", "frame_accent", "none", "background_effect", "none", "pattern", "none", "stripe", "none"));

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

    /** The positions of the cards with a live page: the ones that arrived last, newest first. */
    static List<Long> live(Collection<Long> positions, int limit) {
        List<Long> newest = new ArrayList<>(positions);
        newest.sort(java.util.Collections.reverseOrder());
        return newest.subList(0, Math.min(limit, newest.size()));
    }

    /** How many pages a box with this much memory keeps live. 0: unknown. */
    static int pageLimit(long totalMb) { return totalMb >= 1600 ? 3 : 1; }

    /** The limit after a page stopped while this many were live. */
    static int limitAfterStop(int live, int limit) { return live > 1 ? 1 : limit; }

    /** Whether a card has no face of its own. bare: nothing but a page and buttons. */
    static boolean floats(boolean bare, boolean shown, boolean seeThrough, boolean expanded, boolean asked) {
        return bare && shown && seeThrough && !expanded && !asked;
    }

    /** Whether the request itself says what the card's face looks like. */
    static boolean faceAsked(CardSpec spec) {
        if (spec.requestedLook != null || spec.requestedStyle.containsKey("background")
                || spec.requestedStyle.containsKey("border_color")) return true;
        return !java.util.Collections.disjoint(spec.requestedStyle.keySet(), FLOATING.keySet());
    }
}
