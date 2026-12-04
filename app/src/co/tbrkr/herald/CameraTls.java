package co.tbrkr.herald;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Locale;
import java.util.regex.Pattern;
import javax.net.SocketFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * TLS sockets for rtsps cameras (PLAN-20261204-rtsps-direct). Without a pin the camera's
 * certificate must chain to the system's trust and name its host. With one, the TV accepts exactly
 * the certificate whose SHA-256 (lower-case hex of the DER bytes) Home Assistant read from the camera.
 * Media3 reads the RTSP session over this socket, so RTP stays inside TLS.
 */
final class CameraTls extends SocketFactory {
    static final int DEFAULT_PORT = 322;
    static final Pattern PIN = Pattern.compile("[0-9a-f]{64}");
    private static final int HANDSHAKE_MS = 10_000;

    private final String pin;
    private final SSLSocketFactory trusted;

    /** pin: the camera certificate's SHA-256 as 64 lower-case hex digits, or null to check it normally. */
    CameraTls(String pin) {
        this(pin, null);
    }

    /** trusted: sockets under a test's trust instead of the system's (used without a pin). */
    CameraTls(String pin, SSLSocketFactory trusted) {
        if (pin != null && !PIN.matcher(pin).matches()) throw new IllegalArgumentException("pin");
        this.pin = pin;
        this.trusted = trusted;
    }

    /** True for an rtsps address, the scheme this factory serves. */
    static boolean secure(String url) {
        return url != null && url.regionMatches(true, 0, "rtsps:", 0, 6);
    }

    /**
     * The address Media3 opens for an rtsps URL: scheme rtsp (Media3 1.11.1 refuses other session
     * schemes) and an explicit port, 322 when the URL has none. User info, path and query are kept.
     */
    static String sessionUrl(String url) {
        URI u = URI.create(url);
        String authority = u.getRawAuthority();
        if (!secure(url) || u.getHost() == null || authority == null) throw new IllegalArgumentException("not rtsps");
        int start = url.indexOf("://") + 3;
        String rest = url.substring(start + authority.length());
        return "rtsp://" + authority + (u.getPort() < 0 ? ":" + DEFAULT_PORT : "") + rest;
    }

    @Override public Socket createSocket(String host, int port) throws IOException {
        SSLSocket socket = (SSLSocket) tls().createSocket(host, port);
        try {
            if (pin == null) {
                SSLParameters parameters = socket.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                socket.setSSLParameters(parameters);
            }
            // Handshake here so a refused certificate reaches the player as the cause of its error.
            socket.setSoTimeout(HANDSHAKE_MS);
            socket.startHandshake();
            socket.setSoTimeout(0);
            return socket;
        } catch (IOException | RuntimeException failure) {
            socket.close();
            throw failure;
        }
    }

    @Override public Socket createSocket(String host, int port, InetAddress local, int localPort) {
        throw new UnsupportedOperationException();
    }

    @Override public Socket createSocket(InetAddress host, int port) {
        throw new UnsupportedOperationException();
    }

    @Override public Socket createSocket(InetAddress host, int port, InetAddress local, int localPort) {
        throw new UnsupportedOperationException();
    }

    private SSLSocketFactory tls() throws IOException {
        if (pin == null) return trusted != null ? trusted : (SSLSocketFactory) SSLSocketFactory.getDefault();
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[] {new Pinned(pin)}, null);
            return context.getSocketFactory();
        } catch (GeneralSecurityException unavailable) {
            throw new IOException("TLS unavailable", unavailable);
        }
    }

    static String sha256(byte[] der) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(der);
            StringBuilder hex = new StringBuilder(64);
            for (byte b : digest) hex.append(String.format(Locale.ROOT, "%02x", b & 0xff));
            return hex.toString();
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** Trusts one certificate: the camera's, as Home Assistant saw it. */
    private static final class Pinned implements X509TrustManager {
        private final String pin;

        Pinned(String pin) { this.pin = pin; }

        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            throw new CertificateException("cameras do not authenticate clients");
        }

        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            if (chain == null || chain.length == 0 || !pin.equals(sha256(chain[0].getEncoded())))
                throw new CertificateException("camera certificate does not match cert_sha256");
        }

        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }
}
