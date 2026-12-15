package co.tbrkr.herald;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The text in the pairing QR code, such as
 * {@code herald://pair?h=192.0.2.10&p=7979&f=0123456789abcdef&r=sender&c=012345}: the TV's IPv4 address and port,
 * the first 16 hex digits of its certificate SHA-256, the role and the code. It repeats what the pairing window
 * says, so it grants nothing the six digits don't. Full access has no QR code.
 */
final class PairingUri {
    private static final String PREFIX = "herald://pair?";
    final String host, fingerprint, code;
    final int port;
    final Auth.Role role;

    private PairingUri(String host, int port, String fingerprint, Auth.Role role, String code) {
        if (address(host) == null) throw new IllegalArgumentException("bad host");
        if (port < 1024 || port > 65535) throw new IllegalArgumentException("bad port");
        if (fingerprint == null || !fingerprint.matches("[0-9a-f]{16}")) throw new IllegalArgumentException("bad fingerprint");
        if (role == null || role == Auth.Role.ADMIN) throw new IllegalArgumentException("bad role");
        if (code == null || !code.matches("[0-9]{6}")) throw new IllegalArgumentException("bad code");
        this.host = host;
        this.port = port;
        this.fingerprint = fingerprint;
        this.role = role;
        this.code = code;
    }

    /** The URI for a certificate's full SHA-256 digest. Throws IllegalArgumentException when any part is invalid. */
    static String format(String host, int port, String certSha256, Auth.Role role, String code) {
        if (certSha256 == null || !certSha256.matches("[0-9a-fA-F]{64}")) throw new IllegalArgumentException("bad fingerprint");
        return new PairingUri(host, port, certSha256.substring(0, 16).toLowerCase(Locale.ROOT), role, code).toString();
    }

    /** The same URI, or null when this TV has nothing to put in a QR code. The six digits then work alone. */
    static String offer(String host, int port, String certSha256, Auth.Role role, String code) {
        try {
            return format(host, port, certSha256, role, code);
        } catch (IllegalArgumentException unavailable) {
            return null;
        }
    }

    /** Accepts exactly the five fields, in any order, in the one spelling format() writes. */
    static PairingUri parse(String uri) {
        if (uri == null || uri.length() > 128 || !uri.startsWith(PREFIX)) throw new IllegalArgumentException("not a pairing code");
        Map<String, String> fields = new HashMap<>();
        for (String part : uri.substring(PREFIX.length()).split("&", -1)) {
            if (part.length() < 3 || part.charAt(1) != '=' || "hpfrc".indexOf(part.charAt(0)) < 0
                    || fields.put(part.substring(0, 1), part.substring(2)) != null)
                throw new IllegalArgumentException("bad pairing field");
        }
        if (fields.size() != 5) throw new IllegalArgumentException("missing pairing field");
        if (!fields.get("p").matches("[1-9][0-9]{3,4}")) throw new IllegalArgumentException("bad port");
        Auth.Role role = null;
        for (Auth.Role each : Auth.Role.values()) if (each.key.equals(fields.get("r"))) role = each;
        return new PairingUri(fields.get("h"), Integer.parseInt(fields.get("p")), fields.get("f"), role, fields.get("c"));
    }

    /** The first IPv4 address a phone on the same network can reach, or null. */
    static String lanHost(Iterable<InetAddress> addresses) {
        for (InetAddress each : addresses) {
            String host = each == null ? null : each.getHostAddress();
            if (address(host) != null) return host;
        }
        return null;
    }

    /** A literal IPv4 host address. Names, IPv6, loopback, link-local and multicast give null. Never uses DNS. */
    private static InetAddress address(String host) {
        if (host == null || !host.matches("(0|[1-9][0-9]{0,2})(\\.(0|[1-9][0-9]{0,2})){3}")) return null;
        byte[] bytes = new byte[4];
        String[] parts = host.split("\\.");
        for (int i = 0; i < 4; i++) {
            int part = Integer.parseInt(parts[i]);
            if (part > 255) return null;
            bytes[i] = (byte) part;
        }
        int first = bytes[0] & 255;
        if (first == 0 || first == 127 || first >= 224) return null;
        try {
            InetAddress address = InetAddress.getByAddress(bytes);
            return address.isLinkLocalAddress() ? null : address;
        } catch (UnknownHostException impossible) {
            return null;
        }
    }

    @Override public String toString() {
        return PREFIX + "h=" + host + "&p=" + port + "&f=" + fingerprint + "&r=" + role.key + "&c=" + code;
    }
}
