import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

/**
 * Verifies that every declaration in the Play AAR library manifests is covered by
 * the merged Play manifest consumed by aapt2 link.
 *
 * Usage: java tools/PlayManifestCheck.java <final-play-manifest.xml> <aar>...
 */
public final class PlayManifestCheck {
    private static final String ANDROID_NS = "http://schemas.android.com/apk/res/android";
    private static final String APP_ID = "co.tbrkr.herald";

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("usage: PlayManifestCheck <final-play-manifest.xml> <aar>...");
            System.exit(2);
        }

        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        dbf.setNamespaceAware(true);
        DocumentBuilder builder = dbf.newDocumentBuilder();

        String finalXml = Files.readString(Paths.get(args[0]), StandardCharsets.UTF_8);
        Set<String> present = collectKeys(builder, finalXml);

        Set<String> required = new TreeSet<>();
        for (int i = 1; i < args.length; i++) {
            String aarXml = readAarManifest(args[i]);
            if (aarXml == null) continue;
            aarXml = aarXml.replace("${applicationId}", APP_ID);
            required.addAll(collectKeys(builder, aarXml));
        }

        Set<String> missing = new LinkedHashSet<>();
        for (String key : required) {
            if (!present.contains(key)) {
                missing.add(key);
            }
        }
        if (!missing.isEmpty()) {
            for (String key : missing) {
                System.err.println("MISSING play manifest declaration: " + key);
            }
            System.exit(1);
        }
        System.out.println("CHECK play manifest covers " + required.size() + " library declarations");
    }

    private static String readAarManifest(String aarPath) throws IOException {
        try (ZipFile zip = new ZipFile(aarPath)) {
            ZipEntry entry = zip.getEntry("AndroidManifest.xml");
            if (entry == null) return null;
            try (InputStream in = zip.getInputStream(entry)) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
    }

    private static Set<String> collectKeys(DocumentBuilder builder, String xml) throws Exception {
        Document doc = builder.parse(new InputSource(new StringReader(xml)));
        Element root = doc.getDocumentElement();
        String pkg = root.getAttribute("package");
        if (pkg == null) pkg = "";

        Set<String> keys = new LinkedHashSet<>();
        walk(root, pkg, keys);
        return keys;
    }

    private static void walk(Element el, String pkg, Set<String> keys) {
        String tag = localName(el);
        String parentTag = el.getParentNode() instanceof Element
                ? localName((Element) el.getParentNode())
                : "";

        switch (tag) {
            case "uses-permission": {
                String name = androidName(el);
                if (!name.isEmpty()) keys.add("uses-permission:" + name);
                break;
            }
            case "permission": {
                String name = androidName(el);
                if (!name.isEmpty()) keys.add("permission:" + name);
                break;
            }
            case "activity":
            case "service":
            case "receiver":
            case "provider": {
                String name = resolveComponentName(androidName(el), pkg);
                if (!name.isEmpty()) keys.add(tag + ":" + name);
                break;
            }
            case "meta-data": {
                if ("application".equals(parentTag)
                        || "activity".equals(parentTag)
                        || "service".equals(parentTag)
                        || "receiver".equals(parentTag)
                        || "provider".equals(parentTag)) {
                    String name = androidName(el);
                    if (!name.isEmpty()) keys.add("meta-data:" + name);
                }
                break;
            }
            case "package": {
                if ("queries".equals(parentTag)) {
                    String name = androidName(el);
                    if (!name.isEmpty()) keys.add("queries-package:" + name);
                }
                break;
            }
            case "action": {
                if ("intent".equals(parentTag) && el.getParentNode().getParentNode() instanceof Element
                        && "queries".equals(localName((Element) el.getParentNode().getParentNode()))) {
                    String name = androidName(el);
                    if (!name.isEmpty()) keys.add("queries-intent-action:" + name);
                }
                break;
            }
            default:
                break;
        }

        NodeList children = el.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (n instanceof Element) {
                walk((Element) n, pkg, keys);
            }
        }
    }

    private static String localName(Element el) {
        String local = el.getLocalName();
        return local != null ? local : el.getTagName();
    }

    private static String androidName(Element el) {
        String name = el.getAttributeNS(ANDROID_NS, "name");
        if (name == null || name.isEmpty()) {
            name = el.getAttribute("android:name");
        }
        return name == null ? "" : name.trim();
    }

    private static String resolveComponentName(String name, String pkg) {
        if (name.isEmpty() || pkg.isEmpty()) return name;
        if (name.startsWith(".")) return pkg + name;
        if (name.indexOf('.') < 0) return pkg + "." + name;
        return name;
    }
}
