package co.tbrkr.herald;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Pure MJPEG stream parser and HTTP content-type classifier (PLAN-20261207-camera-reliability).
 *
 * <p>Supports three extraction modes so camera quirks never break or corrupt frames:
 * 1. Multipart boundary + Content-Length (immune to embedded FF D9 inside EXIF thumbnails, with
 *    recovery if a buggy camera overstates Content-Length past the next boundary).
 * 2. Multipart boundary scanning with incremental scan cursor and zero-copy backing buffer when
 *    Content-Length is absent.
 * 3. Raw JPEG SOI (FF D8) to EOI (FF D9) fallback when no multipart boundary is declared or when
 *    a non-compliant camera omits "--" before its boundary.
 */
final class MjpegParser {
    static final int MAX_FRAME_BYTES = 4 * 1024 * 1024;
    private static final int MAX_HEADER_BYTES = 8 * 1024;
    private static final int MAX_BUFFER_BYTES = MAX_FRAME_BYTES + MAX_HEADER_BYTES;

    enum Kind { MJPEG, IMAGE, VIDEO }

    static Kind kindOf(String contentType) {
        if (contentType == null) return Kind.VIDEO;
        String lower = contentType.toLowerCase(Locale.ROOT).trim();
        int semi = lower.indexOf(';');
        String mime = (semi < 0 ? lower : lower.substring(0, semi)).trim();
        if ("multipart/x-mixed-replace".equals(mime) || "multipart/mixed".equals(mime)) return Kind.MJPEG;
        if (mime.startsWith("image/")) return Kind.IMAGE;
        return Kind.VIDEO;
    }

    /** True for non-HTTP(S) URLs or HTTP(S) URLs with an explicit video/playlist extension that never need probing. */
    static boolean surelyVideoUrl(String url) {
        if (url == null) return true;
        String lower = url.toLowerCase(Locale.ROOT).trim();
        if (!(lower.startsWith("http://") || lower.startsWith("https://"))) return true;
        int end = lower.length();
        int q = lower.indexOf('?');
        int h = lower.indexOf('#');
        if (q >= 0 && q < end) end = q;
        if (h >= 0 && h < end) end = h;
        String path = lower.substring(0, end);
        return path.endsWith(".m3u8") || path.endsWith(".mpd") || path.endsWith(".mp4")
                || path.endsWith(".m4v") || path.endsWith(".mkv") || path.endsWith(".webm")
                || path.endsWith(".ts") || path.endsWith(".flv") || path.endsWith(".mov")
                || path.endsWith(".avi") || path.endsWith("/manifest");
    }

    /** Extracts the normalized multipart boundary token (without leading "--"), or null when absent. */
    static String extractBoundary(String contentType) {
        if (contentType == null) return null;
        String[] parts = contentType.split(";");
        for (int i = 1; i < parts.length; i++) {
            String p = parts[i].trim();
            if (p.length() > 9 && p.substring(0, 9).equalsIgnoreCase("boundary=")) {
                String value = p.substring(9).trim();
                if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                    value = value.substring(1, value.length() - 1).trim();
                }
                while (value.startsWith("--")) value = value.substring(2);
                return value.isEmpty() ? null : value;
            }
        }
        return null;
    }

    private static final class Buffer extends ByteArrayOutputStream {
        byte[] raw() { return buf; }
        int length() { return count; }
        void consume(int pos) {
            if (pos <= 0) return;
            if (pos >= count) {
                count = 0;
                return;
            }
            int rem = count - pos;
            System.arraycopy(buf, pos, buf, 0, rem);
            count = rem;
        }
    }

    private byte[] delimiter; // "--<boundary>" or null for raw SOI/EOI mode
    private final Buffer buf = new Buffer();
    private int phase; // 0 = seek boundary, 1 = read headers, 2 = read body
    private int expectedLength = -1;
    private int scanCursor; // avoids O(N^2) rescanning on boundary-delimited streams without Content-Length
    private boolean seenBoundary;
    // Raw SOI/EOI state when delimiter == null
    private boolean inJpeg;
    private int prevByte = -1;

    MjpegParser(String boundary) {
        String clean = boundary == null ? null : boundary.trim();
        if (clean != null) {
            while (clean.startsWith("--")) clean = clean.substring(2);
        }
        this.delimiter = (clean == null || clean.isEmpty()) ? null
                : ("--" + clean).getBytes(StandardCharsets.ISO_8859_1);
    }

    /** Feeds bytes from the network and returns any complete image frames parsed from them. */
    List<byte[]> feed(byte[] chunk, int length) {
        List<byte[]> frames = new ArrayList<>();
        if (chunk == null || length <= 0) return frames;
        if (delimiter == null) {
            feedRawJpeg(chunk, length, frames);
            return frames;
        }
        buf.write(chunk, 0, length);
        if (buf.length() > MAX_BUFFER_BYTES) {
            resetMultipart();
            return frames;
        }
        parseMultipart(frames);
        return frames;
    }

    private void resetMultipart() {
        buf.reset();
        phase = 0;
        expectedLength = -1;
        scanCursor = 0;
    }

    private void parseMultipart(List<byte[]> frames) {
        byte[] data = buf.raw();
        int pos = 0;
        int len = buf.length();
        while (pos < len) {
            if (phase == 0) {
                int idx = indexOf(data, pos, len, delimiter);
                if (idx < 0) {
                    if (!seenBoundary) {
                        if (len - pos > MAX_HEADER_BYTES) {
                            // Non-compliant camera declared a boundary that never appears (e.g. omitted "--"):
                            // switch permanently to raw SOI/EOI scanning and replay the buffered bytes.
                            byte[] copy = buf.toByteArray();
                            delimiter = null;
                            resetMultipart();
                            feedRawJpeg(copy, copy.length, frames);
                            return;
                        }
                        break; // keep buffered bytes for possible raw fallback
                    }
                    int keep = Math.min(len - pos, delimiter.length - 1);
                    pos = len - keep;
                    break;
                }
                int after = idx + delimiter.length;
                int lineEnd = findLineEnd(data, after, len);
                if (lineEnd < 0) {
                    pos = idx;
                    break;
                }
                seenBoundary = true;
                pos = lineEnd;
                phase = 1;
                expectedLength = -1;
                scanCursor = 0;
            } else if (phase == 1) {
                // Handle empty-header parts ("--b\r\n\r\n<JPEG>") and headerless parts ("--b\r\n<JPEG>").
                int rem = len - pos;
                if (rem == 0) break;
                if (data[pos] == '\n') {
                    pos += 1;
                    expectedLength = -1;
                    scanCursor = 0;
                    phase = 2;
                    continue;
                }
                if (data[pos] == '\r') {
                    if (rem < 2) break;
                    if (data[pos + 1] == '\n') {
                        pos += 2;
                        expectedLength = -1;
                        scanCursor = 0;
                        phase = 2;
                        continue;
                    }
                }
                if ((data[pos] & 0xFF) == 0xFF) {
                    if (rem < 2) break;
                    if ((data[pos + 1] & 0xFF) == 0xD8) {
                        expectedLength = -1;
                        scanCursor = 0;
                        phase = 2;
                        continue;
                    }
                }
                int headerEnd = findHeaderEnd(data, pos, len);
                if (headerEnd < 0) {
                    if (rem > MAX_HEADER_BYTES) {
                        pos = len;
                        phase = 0;
                    }
                    break;
                }
                int sepLen = (headerEnd >= 4 && data[headerEnd - 4] == '\r' && data[headerEnd - 3] == '\n'
                        && data[headerEnd - 2] == '\r' && data[headerEnd - 1] == '\n') ? 4 : 2;
                String headers = new String(data, pos, headerEnd - pos - sepLen, StandardCharsets.ISO_8859_1);
                expectedLength = parseContentLength(headers);
                pos = headerEnd;
                scanCursor = 0;
                if (expectedLength > MAX_FRAME_BYTES) {
                    phase = 0;
                    expectedLength = -1;
                } else {
                    phase = 2;
                }
            } else {
                if (expectedLength > 0) {
                    if (len - pos < expectedLength) {
                        // Also check whether an overstated Content-Length ran past the next boundary already in buffer.
                        int early = indexOf(data, pos + Math.max(0, scanCursor), len, delimiter);
                        if (early >= pos) {
                            emitTrimmed(data, pos, early, frames);
                            pos = early;
                            phase = 0;
                            expectedLength = -1;
                            scanCursor = 0;
                            continue;
                        }
                        scanCursor = Math.max(0, (len - pos) - (delimiter.length - 1));
                        break;
                    }
                    int searchEnd = Math.min(len, pos + expectedLength + delimiter.length - 1);
                    int early = indexOf(data, pos + Math.max(0, scanCursor), searchEnd, delimiter);
                    if (early >= pos && early < pos + expectedLength) {
                        emitTrimmed(data, pos, early, frames);
                        pos = early;
                    } else if (len < pos + expectedLength + delimiter.length - 1
                            && hasStraddlingPrefix(data, pos, pos + expectedLength, delimiter)) {
                        scanCursor = Math.max(0, expectedLength - (delimiter.length - 1));
                        break;
                    } else {
                        byte[] frame = new byte[expectedLength];
                        System.arraycopy(data, pos, frame, 0, expectedLength);
                        frames.add(frame);
                        pos += expectedLength;
                    }
                    phase = 0;
                    expectedLength = -1;
                    scanCursor = 0;
                } else {
                    int searchFrom = pos + Math.max(0, scanCursor);
                    int idx = indexOf(data, searchFrom, len, delimiter);
                    if (idx < 0) {
                        if (len - pos > MAX_FRAME_BYTES) {
                            pos = len;
                            phase = 0;
                            scanCursor = 0;
                        } else {
                            scanCursor = Math.max(0, (len - pos) - (delimiter.length - 1));
                        }
                        break;
                    }
                    emitTrimmed(data, pos, idx, frames);
                    pos = idx;
                    phase = 0;
                    scanCursor = 0;
                }
            }
        }
        buf.consume(pos);
    }

    private static void emitTrimmed(byte[] data, int pos, int idx, List<byte[]> frames) {
        int end = idx;
        if (end > pos && data[end - 1] == '\n') end--;
        if (end > pos && data[end - 1] == '\r') end--;
        if (end > pos && end - pos <= MAX_FRAME_BYTES) {
            byte[] frame = new byte[end - pos];
            System.arraycopy(data, pos, frame, 0, end - pos);
            frames.add(frame);
        }
    }

    private void feedRawJpeg(byte[] chunk, int length, List<byte[]> frames) {
        for (int i = 0; i < length; i++) {
            int b = chunk[i] & 0xFF;
            if (!inJpeg) {
                if (prevByte == 0xFF && b == 0xD8) {
                    buf.reset();
                    buf.write(0xFF);
                    buf.write(0xD8);
                    inJpeg = true;
                }
            } else {
                buf.write(b);
                if (buf.length() > MAX_FRAME_BYTES) {
                    buf.reset();
                    inJpeg = false;
                } else if (prevByte == 0xFF && b == 0xD9) {
                    frames.add(buf.toByteArray());
                    buf.reset();
                    inJpeg = false;
                }
            }
            prevByte = b;
        }
    }

    private static int parseContentLength(String headers) {
        for (String line : headers.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.length() > 15 && trimmed.substring(0, 15).equalsIgnoreCase("content-length:")) {
                try {
                    int n = Integer.parseInt(trimmed.substring(15).trim());
                    return n > 0 ? n : -1;
                } catch (NumberFormatException ignored) {
                    return -1;
                }
            }
        }
        return -1;
    }

    private static int findLineEnd(byte[] data, int from, int len) {
        for (int i = from; i < len; i++) {
            if (data[i] == '\n') return i + 1;
        }
        return -1;
    }

    private static int findHeaderEnd(byte[] data, int from, int len) {
        for (int i = from; i + 1 < len; i++) {
            if (data[i] == '\n' && data[i + 1] == '\n') return i + 2;
            if (i + 3 < len && data[i] == '\r' && data[i + 1] == '\n'
                    && data[i + 2] == '\r' && data[i + 3] == '\n') return i + 4;
        }
        return -1;
    }

    private static boolean hasStraddlingPrefix(byte[] data, int pos, int end, byte[] delimiter) {
        int maxS = Math.min(end - pos, delimiter.length - 1);
        for (int s = maxS; s >= 1; s--) {
            int start = end - s;
            boolean match = true;
            for (int j = 0; j < s; j++) {
                if (data[start + j] != delimiter[j]) {
                    match = false;
                    break;
                }
            }
            if (match) return true;
        }
        return false;
    }

    private static int indexOf(byte[] haystack, int from, int len, byte[] needle) {
        int limit = len - needle.length;
        outer:
        for (int i = from; i <= limit; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }
}
