package eu.pajonti.yolk.protocols.eink;

import java.nio.charset.StandardCharsets;

/**
 * Clean-room Apache-2.0 zero-dependency ISO/IEC 18004 QR Code SVG generator (EC Level L, Byte Mode).
 * Supports Versions 1..5 (single-block Reed-Solomon GF(256), capacity up to 106 UTF-8 bytes) and
 * Version 6 (2-block Reed-Solomon, capacity up to 134 UTF-8 bytes), producing razor-sharp monochrome
 * SVG ideal for E-Ink displays.
 */
public final class QrSvgGenerator {

    private static final int[] EXP = new int[512];
    private static final int[] LOG = new int[256];

    static {
        int x = 1;
        for (int i = 0; i < 255; i++) {
            EXP[i] = x;
            LOG[x] = i;
            x <<= 1;
            if ((x & 0x100) != 0) x ^= 0x11D;
        }
        for (int i = 255; i < 512; i++) {
            EXP[i] = EXP[i - 255];
        }
    }

    // Version specs for EC Level L: {version, size, totalDataBytes, ecBytesPerBlock, blocks, alignCoord}
    private static final int[][] SPECS = {
            {1, 21, 19, 7, 1, -1},
            {2, 25, 34, 10, 1, 18},
            {3, 29, 55, 15, 1, 22},
            {4, 33, 80, 20, 1, 26},
            {5, 37, 108, 26, 1, 30},
            {6, 41, 136, 18, 2, 34}
    };

    private QrSvgGenerator() {}

    public static String renderSvg(String payload) {
        boolean[][] matrix = encode(payload == null ? "" : payload);
        int size = matrix.length;
        int quiet = 4;
        int total = size + quiet * 2;
        StringBuilder sb = new StringBuilder();
        sb.append("<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 ").append(total).append(' ').append(total)
                .append("\" width=\"220\" height=\"220\" shape-rendering=\"crispEdges\" role=\"img\" aria-label=\"QR Code\">");
        sb.append("<rect width=\"100%\" height=\"100%\" fill=\"#ffffff\"/>");
        sb.append("<path fill=\"#000000\" d=\"");
        for (int r = 0; r < size; r++) {
            for (int c = 0; c < size; c++) {
                if (matrix[r][c]) {
                    sb.append('M').append(c + quiet).append(' ').append(r + quiet).append("h1v1h-1z");
                }
            }
        }
        sb.append("\"/></svg>");
        return sb.toString();
    }

    public static boolean[][] encode(String text) {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        int[] spec = null;
        for (int[] s : SPECS) {
            // Byte mode overhead: 4 bits mode + 8 bits length + 4 bits terminator = 2 bytes max
            if (data.length + 2 <= s[2]) {
                spec = s;
                break;
            }
        }
        if (spec == null) {
            // Truncate overly long URL gracefully to fit v6-L
            byte[] trimmed = new byte[134];
            System.arraycopy(data, 0, trimmed, 0, 134);
            data = trimmed;
            spec = SPECS[SPECS.length - 1];
        }

        int version = spec[0];
        int size = spec[1];
        int totalDataBytes = spec[2];
        int ecBytes = spec[3];
        int blocks = spec[4];
        int align = spec[5];

        byte[] dataCodewords = buildDataCodewords(data, totalDataBytes);
        byte[] allCodewords = interleaveWithEc(dataCodewords, blocks, ecBytes);

        boolean[][] modules = new boolean[size][size];
        boolean[][] isFunction = new boolean[size][size];

        placeFunctionPatterns(modules, isFunction, version, size, align);
        placeDataBits(modules, isFunction, allCodewords);
        applyMask0(modules, isFunction);
        writeFormatBits(modules, isFunction, 0); // EC Level L (01), Mask 0 (000)
        return modules;
    }

    private static byte[] buildDataCodewords(byte[] input, int capacityBytes) {
        int bitCapacity = capacityBytes * 8;
        int[] bits = new int[bitCapacity];
        int pos = 0;
        // Mode 0100 (Byte mode)
        pos = appendBits(bits, pos, 0b0100, 4);
        // Character count (8 bits for versions 1..9)
        pos = appendBits(bits, pos, input.length, 8);
        for (byte b : input) {
            pos = appendBits(bits, pos, b & 0xFF, 8);
        }
        // Terminator up to 4 zeros
        int term = Math.min(4, bitCapacity - pos);
        pos += term;
        // Pad to byte boundary
        while (pos % 8 != 0) pos++;

        byte[] out = new byte[capacityBytes];
        for (int i = 0; i < pos / 8; i++) {
            int val = 0;
            for (int b = 0; b < 8; b++) {
                val = (val << 1) | bits[i * 8 + b];
            }
            out[i] = (byte) val;
        }
        // Pad codewords 0xEC, 0x11
        int idx = pos / 8;
        boolean alt = true;
        while (idx < capacityBytes) {
            out[idx++] = (byte) (alt ? 0xEC : 0x11);
            alt = !alt;
        }
        return out;
    }

    private static byte[] interleaveWithEc(byte[] data, int blocks, int ecPerBlock) {
        int dataPerBlock = data.length / blocks;
        byte[][] dataBlocks = new byte[blocks][dataPerBlock];
        byte[][] ecBlocks = new byte[blocks][ecPerBlock];
        int[] gen = rsGenerator(ecPerBlock);

        for (int b = 0; b < blocks; b++) {
            System.arraycopy(data, b * dataPerBlock, dataBlocks[b], 0, dataPerBlock);
            ecBlocks[b] = rsRemainder(dataBlocks[b], gen);
        }

        byte[] out = new byte[data.length + blocks * ecPerBlock];
        int k = 0;
        for (int i = 0; i < dataPerBlock; i++) {
            for (int b = 0; b < blocks; b++) {
                out[k++] = dataBlocks[b][i];
            }
        }
        for (int i = 0; i < ecPerBlock; i++) {
            for (int b = 0; b < blocks; b++) {
                out[k++] = ecBlocks[b][i];
            }
        }
        return out;
    }

    private static int[] rsGenerator(int degree) {
        int[] poly = new int[]{1};
        for (int i = 0; i < degree; i++) {
            int[] next = new int[poly.length + 1];
            int factor = EXP[i];
            for (int j = 0; j < poly.length; j++) {
                next[j] ^= poly[j];
                next[j + 1] ^= gfMul(poly[j], factor);
            }
            poly = next;
        }
        return poly;
    }

    private static byte[] rsRemainder(byte[] data, int[] gen) {
        int ecLen = gen.length - 1;
        int[] rem = new int[ecLen];
        for (byte b : data) {
            int factor = (b & 0xFF) ^ rem[0];
            System.arraycopy(rem, 1, rem, 0, ecLen - 1);
            rem[ecLen - 1] = 0;
            for (int j = 0; j < ecLen; j++) {
                rem[j] ^= gfMul(gen[j + 1], factor);
            }
        }
        byte[] out = new byte[ecLen];
        for (int i = 0; i < ecLen; i++) out[i] = (byte) rem[i];
        return out;
    }

    private static int gfMul(int a, int b) {
        if (a == 0 || b == 0) return 0;
        return EXP[LOG[a] + LOG[b]];
    }

    private static void placeFunctionPatterns(boolean[][] m, boolean[][] fn, int version, int size, int align) {
        // Finder patterns + separators
        drawFinder(m, fn, 3, 3);
        drawFinder(m, fn, 3, size - 4);
        drawFinder(m, fn, size - 4, 3);

        // Alignment pattern (Versions 2..6 have single alignment pattern at (align, align))
        if (align > 0) {
            for (int dr = -2; dr <= 2; dr++) {
                for (int dc = -2; dc <= 2; dc++) {
                    int dist = Math.max(Math.abs(dr), Math.abs(dc));
                    setFn(m, fn, align + dr, align + dc, dist != 1);
                }
            }
        }

        // Timing patterns
        for (int i = 8; i < size - 8; i++) {
            boolean dark = (i % 2 == 0);
            if (!fn[6][i]) setFn(m, fn, 6, i, dark);
            if (!fn[i][6]) setFn(m, fn, i, 6, dark);
        }

        // Dark module
        setFn(m, fn, 4 * version + 9, 8, true);

        // Reserve format information areas
        for (int i = 0; i <= 8; i++) {
            if (!fn[8][i]) fn[8][i] = true;
            if (!fn[i][8]) fn[i][8] = true;
        }
        for (int i = size - 8; i < size; i++) {
            if (!fn[8][i]) fn[8][i] = true;
            if (!fn[i][8]) fn[i][8] = true;
        }
    }

    private static void drawFinder(boolean[][] m, boolean[][] fn, int cy, int cx) {
        int size = m.length;
        for (int dy = -4; dy <= 4; dy++) {
            for (int dx = -4; dx <= 4; dx++) {
                int y = cy + dy;
                int x = cx + dx;
                if (y < 0 || y >= size || x < 0 || x >= size) continue;
                int dist = Math.max(Math.abs(dy), Math.abs(dx));
                boolean dark = (dist != 2 && dist != 4);
                setFn(m, fn, y, x, dark);
            }
        }
    }

    private static void placeDataBits(boolean[][] m, boolean[][] fn, byte[] codewords) {
        int size = m.length;
        int bitIdx = 0;
        int totalBits = codewords.length * 8;
        boolean upward = true;

        for (int right = size - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5; // skip vertical timing column
            for (int step = 0; step < size; step++) {
                int r = upward ? (size - 1 - step) : step;
                for (int offset = 0; offset < 2; offset++) {
                    int c = right - offset;
                    if (!fn[r][c]) {
                        boolean dark = false;
                        if (bitIdx < totalBits) {
                            dark = ((codewords[bitIdx >>> 3] >>> (7 - (bitIdx & 7))) & 1) != 0;
                            bitIdx++;
                        }
                        m[r][c] = dark;
                    }
                }
            }
            upward = !upward;
        }
    }

    private static void applyMask0(boolean[][] m, boolean[][] fn) {
        int size = m.length;
        for (int r = 0; r < size; r++) {
            for (int c = 0; c < size; c++) {
                if (!fn[r][c] && ((r + c) % 2 == 0)) {
                    m[r][c] = !m[r][c];
                }
            }
        }
    }

    private static void writeFormatBits(boolean[][] m, boolean[][] fn, int mask) {
        int size = m.length;
        // EC Level L = 01, combined with 3-bit mask
        int data = (0b01 << 3) | (mask & 0b111);
        int rem = data;
        for (int i = 0; i < 10; i++) {
            rem = (rem << 1) ^ (((rem >>> 9) & 1) * 0x537);
        }
        int bits = ((data << 10) | rem) ^ 0x5412;

        // First copy around top-left finder
        for (int i = 0; i <= 5; i++) setFn(m, fn, 8, i, bit(bits, 14 - i));
        setFn(m, fn, 8, 7, bit(bits, 8));
        setFn(m, fn, 8, 8, bit(bits, 7));
        setFn(m, fn, 7, 8, bit(bits, 6));
        for (int i = 9; i < 15; i++) setFn(m, fn, 14 - i, 8, bit(bits, 14 - i));

        // Second copy along bottom-left and top-right finders
        for (int i = 0; i < 8; i++) setFn(m, fn, 8, size - 1 - i, bit(bits, i));
        for (int i = 8; i < 15; i++) setFn(m, fn, size - 15 + i, 8, bit(bits, i));
    }

    private static boolean bit(int val, int idx) {
        return ((val >>> idx) & 1) != 0;
    }

    private static void setFn(boolean[][] m, boolean[][] fn, int r, int c, boolean dark) {
        m[r][c] = dark;
        fn[r][c] = true;
    }

    private static int appendBits(int[] bits, int pos, int val, int count) {
        for (int i = count - 1; i >= 0; i--) {
            bits[pos++] = (val >>> i) & 1;
        }
        return pos;
    }
}
