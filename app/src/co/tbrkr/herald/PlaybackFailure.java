package co.tbrkr.herald;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.PortUnreachableException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.security.cert.CertificateException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLPeerUnverifiedException;

/**
 * Why a camera feed failed: a reason key for card.media events and a caption line for the TV
 * (PLAN-20261204-camera-host-reach T04). Pure Java, so Media3's error codes are copied here.
 */
final class PlaybackFailure {
    // androidx.media3.common.PlaybackException codes (Media3 1.11.1).
    static final int IO_NETWORK_CONNECTION_FAILED = 2001, IO_NETWORK_CONNECTION_TIMEOUT = 2002,
            IO_BAD_HTTP_STATUS = 2004, IO_FILE_NOT_FOUND = 2005, DECODING_FORMAT_UNSUPPORTED = 4005;

    static final PlaybackFailure UNKNOWN = new PlaybackFailure(null, "");
    static final PlaybackFailure NO_PICTURE = new PlaybackFailure("no_picture", "No picture from the camera");
    static final PlaybackFailure CERTIFICATE = new PlaybackFailure("certificate", "Camera certificate not trusted");
    static final PlaybackFailure TLS = new PlaybackFailure("tls", "Secure connection failed");
    /** Media3 refused the stream description: no H.264/H.265 setup (sprop) or no fmtp (PLAN-20261209 T03). */
    static final PlaybackFailure SETUP = new PlaybackFailure("format", "Stream is missing its video setup");
    private static final String[] SETUP_MESSAGES = {
        "missing attribute fmtp", "missing sprop", "empty sprop value", "missing profile-level-id"};

    /** Media3's RTSP refusal ("DESCRIBE 404") and HTTP status ("Response code: 404") messages. */
    private static final Pattern STATUS = Pattern.compile(
            "^(?:(?:OPTIONS|DESCRIBE|SETUP|PLAY|PAUSE|TEARDOWN|GET_PARAMETER|SET_PARAMETER|ANNOUNCE|RECORD|REDIRECT)"
                    + "|Response code:) (\\d{3})$");
    private static final int HOST_LIMIT = 64;

    /** Null when the cause is unknown; the caption then says only that the view is unavailable or ended. */
    final String reason;
    final String detail;

    private PlaybackFailure(String reason, String detail) {
        this.reason = reason;
        this.detail = detail;
    }

    /** A Media3 player error: its code, the exception (walked through its causes) and the source URL. */
    static PlaybackFailure of(int code, Throwable error, String url) {
        String where = where(url);
        int depth = 0;
        // An rtsps handshake (CameraTls) wraps the certificate refusal in an SSLException.
        for (Throwable t = error; t != null && depth < 8; t = t.getCause(), depth++)
            if (t instanceof CertificateException || t instanceof SSLPeerUnverifiedException) return CERTIFICATE;
        depth = 0;
        for (Throwable t = error; t != null && depth < 8; t = t.getCause(), depth++) {
            if (t instanceof SSLException) return TLS;
            if (t instanceof UnknownHostException) return host(where);
            if (t instanceof ConnectException || t instanceof NoRouteToHostException
                    || t instanceof PortUnreachableException) return connect(where);
            if (t instanceof SocketTimeoutException) return timeout(where);
            String message = t.getMessage();
            if (message == null) continue;
            Matcher m = STATUS.matcher(message.trim());
            if (m.matches()) return status(Integer.parseInt(m.group(1)));
            String lower = message.toLowerCase(java.util.Locale.ROOT);
            for (String setup : SETUP_MESSAGES) if (lower.contains(setup)) return SETUP;
            if (message.equals("No playable track.") || message.equals("SDP format error."))
                return new PlaybackFailure("format", "Unsupported video format");
        }
        if (code == IO_NETWORK_CONNECTION_FAILED) return connect(where);
        if (code == IO_NETWORK_CONNECTION_TIMEOUT) return timeout(where);
        if (code == IO_FILE_NOT_FOUND) return status(404);
        if (code == IO_BAD_HTTP_STATUS) return new PlaybackFailure("status", "The camera refused the stream");
        if (code == DECODING_FORMAT_UNSUPPORTED || code >= 3001 && code <= 3004)
            return new PlaybackFailure("format", "Unsupported video format");
        if ((code >= 4001 && code <= 4006) || (code >= 7000 && code <= 7001))
            return new PlaybackFailure("decode", "Can't decode this video");
        if (code >= 5001 && code <= 5004)
            return new PlaybackFailure("audio", "Audio playback failed");
        return UNKNOWN;
    }

    /** A WebRTC page failure: "connection failed", "connection disconnected", "whep 404", "remote <code>" or a script error. */
    static PlaybackFailure web(String message, String whepUrl) {
        String m = message == null ? "" : message.trim();
        if (m.startsWith("remote ")) return new PlaybackFailure("relay", "Home Assistant could not open the camera");
        if (m.equals("connection disconnected")) return new PlaybackFailure("webrtc", "WebRTC connection lost");
        Matcher whep = Pattern.compile("^whep (\\d{3})$").matcher(m);
        if (whep.matches()) return status(Integer.parseInt(whep.group(1)));
        return new PlaybackFailure("webrtc", "WebRTC connection failed");
    }

    String caption(boolean rendered) {
        String head = rendered ? "Live view ended" : "Live view unavailable";
        return detail.isEmpty() ? head : head + "\n" + detail;
    }

    /** The detail line of a caption made by caption(), or "" (wall cells pair it with their own state). */
    static String detailOf(String caption) {
        int line = caption == null ? -1 : caption.indexOf('\n');
        return line < 0 ? "" : caption.substring(line + 1);
    }

    private static PlaybackFailure status(int status) {
        if (status == 401 || status == 403) return new PlaybackFailure("login", "Login refused");
        if (status == 404 || status == 410) return new PlaybackFailure("not_found", "Stream not found");
        return new PlaybackFailure("status", "The camera replied " + status);
    }

    private static PlaybackFailure host(String where) {
        return new PlaybackFailure("host", "Can't find " + (where == null ? "the camera" : hostOnly(where)));
    }

    private static PlaybackFailure connect(String where) {
        return new PlaybackFailure("connect", "Can't connect to " + (where == null ? "the camera" : where));
    }

    private static PlaybackFailure timeout(String where) {
        return new PlaybackFailure("timeout", "No answer from " + (where == null ? "the camera" : where));
    }

    /** host or host:port of a URL, never its user info; null when it has no host. */
    static String where(String url) {
        if (url == null) return null;
        try {
            URI u = URI.create(url);
            String host = u.getHost();
            if (host == null || host.isEmpty()) return null;
            String hostPort = u.getPort() < 0 ? host : host + ":" + u.getPort();
            return hostPort.length() <= HOST_LIMIT ? hostPort : hostPort.substring(0, HOST_LIMIT - 1) + "…";
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static String hostOnly(String where) {
        if (where.startsWith("[")) {
            int end = where.indexOf(']');
            return end < 0 ? where : where.substring(0, end + 1);
        }
        int colon = where.lastIndexOf(':');
        return colon < 0 ? where : where.substring(0, colon);
    }
}
