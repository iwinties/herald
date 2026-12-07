package co.tbrkr.herald;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Compact, zero-dependency ISO/IEC 18004 QR Code encoder (Byte mode, Error Correction M, Versions 1–6).
 *
 * <p>Handles up to 106 UTF-8 bytes (e.g. {@code https://herald.tbrkr.co/activate?code=ABCD-1234} fits in
 * Version 4, 33×33 modules) for crisp on-TV scanning without pulling third-party imaging libraries.
 */
final class QrCode {
    final int version;
    final int size;
    private final boolean[][] modules;
    private final boolean[][] isFunction;

    // Total codewords, ECC codewords per block, and number of blocks for ECC Level M, Versions 1..6.
    private static final int[] TOTAL_CODEWORDS = {0, 26, 44, 70, 100, 134, 172};
    private static final int[] ECC_PER_BLOCK   = {0, 10, 16, 26,  18,  24,  16};
    private static final int[] NUM_BLOCKS      = {0,  1,  1,  1,   2,   2,   4};
    // Alignment pattern center positions for Versions 2..6.
    private static final int[][] ALIGN_POS = {
            {}, {}, {6, 18}, {6, 22}, {6, 26}, {6, 30}, {6, 34}
    };

    private QrCode(int version, byte[] dataCodewords) {
        this.version = version;
        this.size = version * 4 + 17;
        this.modules = new boolean[size][size];
        this.isFunction = new boolean[size][size];

        drawFunctionPatterns();
        byte[] allCodewords = addEccAndInterleave(dataCodewords);
        drawCodewords(allCodewords);

        int bestMask = 0;
        int minPenalty = Integer.MAX_VALUE;
        for (int mask = 0; mask < 8; mask++) {
            applyMask(mask);
            drawFormatBits(mask);
            int penalty = penaltyScore();
            if (penalty < minPenalty) {
                minPenalty = penalty;
                bestMask = mask;
            }
            applyMask(mask); // Unapply (XOR is self-inverse).
        }
        applyMask(bestMask);
        drawFormatBits(bestMask);
    }

    static QrCode encodeText(String text) {
        if (text == null) throw new IllegalArgumentException("null text");
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        int ver = -1;
        int dataCapBytes = 0;
        for (int v = 1; v <= 6; v++) {
            int dataCodewords = TOTAL_CODEWORDS[v] - ECC_PER_BLOCK[v] * NUM_BLOCKS[v];
            int headerBits = 4 + 8; // Mode (4) + Byte count for v1..9 (8)
            int maxBytes = (dataCodewords * 8 - headerBits) / 8;
            if (bytes.length <= maxBytes) {
                ver = v;
                dataCapBytes = dataCodewords;
                break;
            }
        }
        if (ver < 0) throw new IllegalArgumentException("text too long for QR v1-6: " + bytes.length);

        BitBuf bb = new BitBuf();
        bb.append(0b0100, 4); // Byte mode
        bb.append(bytes.length, 8);
        for (byte b : bytes) bb.append(b & 0xFF, 8);

        int capBits = dataCapBytes * 8;
        int terminator = Math.min(4, capBits - bb.length);
        bb.append(0, terminator);
        bb.append(0, (8 - (bb.length % 8)) % 8);

        int padByte = 0xEC;
        while (bb.length < capBits) {
            bb.append(padByte, 8);
            padByte = (padByte == 0xEC) ? 0x11 : 0xEC;
        }
        return new QrCode(ver, bb.toBytes());
    }

    boolean getModule(int x, int y) {
        return x >= 0 && x < size && y >= 0 && y < size && modules[y][x];
    }

    private void setFunctionModule(int x, int y, boolean dark) {
        modules[y][x] = dark;
        isFunction[y][x] = true;
    }

    private void drawFunctionPatterns() {
        // Timing patterns
        for (int i = 0; i < size; i++) {
            setFunctionModule(6, i, i % 2 == 0);
            setFunctionModule(i, 6, i % 2 == 0);
        }
        // Three finder patterns + separators
        drawFinder(3, 3);
        drawFinder(size - 4, 3);
        drawFinder(3, size - 4);
        // Alignment patterns (Versions 2..6 have one at (alignPos[1], alignPos[1]))
        int[] ap = ALIGN_POS[version];
        if (ap.length == 2) {
            drawAlignment(ap[1], ap[1]);
        }
        // Reserve format areas (actual bits written after masking)
        drawFormatBits(0);
    }

    private void drawFinder(int cx, int cy) {
        for (int dy = -4; dy <= 4; dy++) {
            for (int dx = -4; dx <= 4; dx++) {
                int x = cx + dx, y = cy + dy;
                if (x < 0 || x >= size || y < 0 || y >= size) continue;
                int dist = Math.max(Math.abs(dx), Math.abs(dy));
                setFunctionModule(x, y, dist != 2 && dist != 4);
            }
        }
    }

    private void drawAlignment(int cx, int cy) {
        for (int dy = -2; dy <= 2; dy++) {
            for (int dx = -2; dx <= 2; dx++) {
                setFunctionModule(cx + dx, cy + dy, Math.max(Math.abs(dx), Math.abs(dy)) != 1);
            }
        }
    }

    private void drawFormatBits(int mask) {
        // ECC Level M format indicator is 00 (0).
        int data = (0 << 3) | mask;
        int rem = data;
        for (int i = 0; i < 10; i++) rem = (rem << 1) ^ ((rem >>> 9) * 0x537);
        int bits = ((data << 10) | rem) ^ 0x5412;

        // First copy around top-left finder
        for (int i = 0; i <= 5; i++) setFunctionModule(8, i, ((bits >>> i) & 1) != 0);
        setFunctionModule(8, 7, ((bits >>> 6) & 1) != 0);
        setFunctionModule(8, 8, ((bits >>> 7) & 1) != 0);
        setFunctionModule(7, 8, ((bits >>> 8) & 1) != 0);
        for (int i = 9; i < 15; i++) setFunctionModule(14 - i, 8, ((bits >>> i) & 1) != 0);

        // Second copy along bottom-left & top-right
        for (int i = 0; i < 8; i++) setFunctionModule(size - 1 - i, 8, ((bits >>> i) & 1) != 0);
        for (int i = 8; i < 15; i++) setFunctionModule(8, size - 15 + i, ((bits >>> i) & 1) != 0);
        setFunctionModule(8, size - 8, true); // Always-dark module
    }

    private byte[] addEccAndInterleave(byte[] data) {
        int numBlocks = NUM_BLOCKS[version];
        int eccLen = ECC_PER_BLOCK[version];
        int totalLen = TOTAL_CODEWORDS[version];
        int shortBlockLen = totalLen / numBlocks;
        int numShortBlocks = numBlocks - (totalLen % numBlocks);
        int shortDataLen = shortBlockLen - eccLen;

        byte[] rsDiv = rsComputeDivisor(eccLen);
        byte[][] blocks = new byte[numBlocks][];
        int k = 0;
        for (int i = 0; i < numBlocks; i++) {
            int dataLen = shortDataLen + (i < numShortBlocks ? 0 : 1);
            byte[] dat = Arrays.copyOfRange(data, k, k + dataLen);
            k += dataLen;
            byte[] ecc = rsComputeRemainder(dat, rsDiv);
            byte[] blk = new byte[dataLen + eccLen];
            System.arraycopy(dat, 0, blk, 0, dataLen);
            System.arraycopy(ecc, 0, blk, dataLen, eccLen);
            blocks[i] = blk;
        }

        byte[] result = new byte[totalLen];
        int out = 0;
        int maxDataLen = shortDataLen + (numShortBlocks < numBlocks ? 1 : 0);
        for (int i = 0; i < maxDataLen; i++) {
            for (int b = 0; b < numBlocks; b++) {
                int bDataLen = blocks[b].length - eccLen;
                if (i < bDataLen) result[out++] = blocks[b][i];
            }
        }
        for (int i = 0; i < eccLen; i++) {
            for (int b = 0; b < numBlocks; b++) {
                int bDataLen = blocks[b].length - eccLen;
                result[out++] = blocks[b][bDataLen + i];
            }
        }
        return result;
    }

    private void drawCodewords(byte[] data) {
        int bitIdx = 0;
        int totalBits = data.length * 8;
        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;
            for (int vert = 0; vert < size; vert++) {
                for (int j = 0; j < 2; j++) {
                    int x = right - j;
                    boolean upward = ((right + 1) & 2) == 0;
                    int y = upward ? (size - 1 - vert) : vert;
                    if (!isFunction[y][x] && bitIdx < totalBits) {
                        modules[y][x] = ((data[bitIdx >>> 3] >>> (7 - (bitIdx & 7))) & 1) != 0;
                        bitIdx++;
                    }
                }
            }
        }
    }

    private void applyMask(int mask) {
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                if (isFunction[y][x]) continue;
                boolean inv;
                switch (mask) {
                    case 0: inv = (x + y) % 2 == 0; break;
                    case 1: inv = y % 2 == 0; break;
                    case 2: inv = x % 3 == 0; break;
                    case 3: inv = (x + y) % 3 == 0; break;
                    case 4: inv = (x / 3 + y / 2) % 2 == 0; break;
                    case 5: inv = (x * y) % 2 + (x * y) % 3 == 0; break;
                    case 6: inv = ((x * y) % 2 + (x * y) % 3) % 2 == 0; break;
                    default: inv = ((x + y) % 2 + (x * y) % 3) % 2 == 0; break;
                }
                if (inv) modules[y][x] = !modules[y][x];
            }
        }
    }

    private int penaltyScore() {
        int score = 0;
        int[] runHistory = new int[7];
        // Rules 1 & 3 horizontally: runs of 5+ same-color modules + finder-like 1:1:3:1:1 patterns.
        for (int y = 0; y < size; y++) {
            boolean runColor = false;
            int runX = 0;
            Arrays.fill(runHistory, 0);
            for (int x = 0; x < size; x++) {
                if (modules[y][x] == runColor) {
                    runX++;
                    if (runX == 5) score += 3;
                    else if (runX > 5) score += 1;
                } else {
                    finderPenaltyAddHistory(runX, runHistory);
                    if (!runColor) score += finderPenaltyCountPatterns(runHistory) * 40;
                    runColor = modules[y][x];
                    runX = 1;
                }
            }
            score += finderPenaltyTerminateAndCount(runColor, runX, runHistory) * 40;
        }
        // Rules 1 & 3 vertically.
        for (int x = 0; x < size; x++) {
            boolean runColor = false;
            int runY = 0;
            Arrays.fill(runHistory, 0);
            for (int y = 0; y < size; y++) {
                if (modules[y][x] == runColor) {
                    runY++;
                    if (runY == 5) score += 3;
                    else if (runY > 5) score += 1;
                } else {
                    finderPenaltyAddHistory(runY, runHistory);
                    if (!runColor) score += finderPenaltyCountPatterns(runHistory) * 40;
                    runColor = modules[y][x];
                    runY = 1;
                }
            }
            score += finderPenaltyTerminateAndCount(runColor, runY, runHistory) * 40;
        }
        // Rule 2: 2x2 solid blocks
        for (int y = 0; y < size - 1; y++) {
            for (int x = 0; x < size - 1; x++) {
                boolean c = modules[y][x];
                if (c == modules[y][x + 1] && c == modules[y + 1][x] && c == modules[y + 1][x + 1]) score += 3;
            }
        }
        // Rule 4: dark/light balance
        int dark = 0;
        for (int y = 0; y < size; y++)
            for (int x = 0; x < size; x++)
                if (modules[y][x]) dark++;
        int k = Math.abs(dark * 20 - size * size * 10) / (size * size);
        score += k * 10;
        return score;
    }

    private int finderPenaltyCountPatterns(int[] runHistory) {
        int n = runHistory[1];
        boolean core = n > 0 && runHistory[2] == n && runHistory[3] == n * 3
                && runHistory[4] == n && runHistory[5] == n;
        return (core && runHistory[0] >= n * 4 && runHistory[6] >= n ? 1 : 0)
                + (core && runHistory[6] >= n * 4 && runHistory[0] >= n ? 1 : 0);
    }

    private int finderPenaltyTerminateAndCount(boolean currentRunColor, int currentRunLength, int[] runHistory) {
        if (currentRunColor) {
            finderPenaltyAddHistory(currentRunLength, runHistory);
            currentRunLength = 0;
        }
        currentRunLength += size;
        finderPenaltyAddHistory(currentRunLength, runHistory);
        return finderPenaltyCountPatterns(runHistory);
    }

    private void finderPenaltyAddHistory(int currentRunLength, int[] runHistory) {
        if (runHistory[0] == 0) currentRunLength += size;
        System.arraycopy(runHistory, 0, runHistory, 1, runHistory.length - 1);
        runHistory[0] = currentRunLength;
    }

    private static byte[] rsComputeDivisor(int degree) {
        byte[] result = new byte[degree];
        result[degree - 1] = 1;
        int root = 1;
        for (int i = 0; i < degree; i++) {
            for (int j = 0; j < degree; j++) {
                result[j] = (byte) rsMultiply(result[j] & 0xFF, root);
                if (j + 1 < degree) result[j] ^= result[j + 1];
            }
            root = rsMultiply(root, 0x02);
        }
        return result;
    }

    private static byte[] rsComputeRemainder(byte[] data, byte[] divisor) {
        byte[] result = new byte[divisor.length];
        for (byte b : data) {
            int factor = (b ^ result[0]) & 0xFF;
            System.arraycopy(result, 1, result, 0, result.length - 1);
            result[result.length - 1] = 0;
            for (int i = 0; i < result.length; i++) {
                result[i] ^= (byte) rsMultiply(divisor[i] & 0xFF, factor);
            }
        }
        return result;
    }

    private static int rsMultiply(int x, int y) {
        int z = 0;
        for (int i = 7; i >= 0; i--) {
            z = (z << 1) ^ ((z >>> 7) * 0x11D);
            z ^= ((y >>> i) & 1) * x;
        }
        return z;
    }

    private static final class BitBuf {
        private byte[] buf = new byte[32];
        int length;

        void append(int val, int len) {
            for (int i = len - 1; i >= 0; i--) {
                int byteIdx = length >>> 3;
                if (byteIdx >= buf.length) buf = Arrays.copyOf(buf, buf.length * 2);
                if (((val >>> i) & 1) != 0) buf[byteIdx] |= (byte) (1 << (7 - (length & 7)));
                length++;
            }
        }

        byte[] toBytes() {
            return Arrays.copyOf(buf, (length + 7) >>> 3);
        }
    }
}
