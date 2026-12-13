package io.github.spingday97.xingzhizc;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Frame Weave v1（1:1 移植自星织 2.3.0 本地算表引擎：SHA-256 + ChaCha20）。
 */
public final class XingzhiWeave {
    private XingzhiWeave() {}

    private static int rotr(int x, int n) {
        return (x >>> n) | (x << (32 - n));
    }

    private static int[] deriveKey(String password) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(password.getBytes(StandardCharsets.UTF_8));
            int[] key = new int[8];
            for (int i = 0; i < 8; i++) {
                int o = i * 4;
                key[i] = (d[o] & 0xFF)
                        | ((d[o + 1] & 0xFF) << 8)
                        | ((d[o + 2] & 0xFF) << 16)
                        | ((d[o + 3] & 0xFF) << 24);
            }
            return key;
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    private static final class Stream {
        private final int[] state = new int[16];
        private final int[] block = new int[16];
        final int tag;
        private int cursor;

        Stream(String password, byte[] h) {
            int[] key = deriveKey(password);
            state[0] = 0x61707865;
            state[1] = 0x3320646e;
            state[2] = 0x79622d32;
            state[3] = 0x6b206574;
            System.arraycopy(key, 0, state, 4, 8);
            state[12] = 0;
            state[13] = 0x76616557;
            state[14] = 0x31762e65;
            state[15] = 0x3a
                    | ((h[0] & 0xFF) << 8)
                    | ((h[1] & 0xFF) << 16)
                    | ((h[2] & 0xFF) << 24);
            refill();
            tag = block[0] & 0xFFFF;
            cursor = 32; // Counter 0 reserved exclusively for tag check
        }

        private static void quarter(int[] x, int a, int b, int c, int d) {
            x[a] += x[b]; x[d] = rotr(x[d] ^ x[a], 16);
            x[c] += x[d]; x[b] = rotr(x[b] ^ x[c], 20);
            x[a] += x[b]; x[d] = rotr(x[d] ^ x[a], 24);
            x[c] += x[d]; x[b] = rotr(x[b] ^ x[c], 25);
        }

        private void refill() {
            int[] x = block;
            System.arraycopy(state, 0, x, 0, 16);
            for (int i = 0; i < 10; i++) {
                quarter(x, 0, 4, 8, 12);  quarter(x, 1, 5, 9, 13);
                quarter(x, 2, 6, 10, 14); quarter(x, 3, 7, 11, 15);
                quarter(x, 0, 5, 10, 15); quarter(x, 1, 6, 11, 12);
                quarter(x, 2, 7, 8, 13);  quarter(x, 3, 4, 9, 14);
            }
            for (int i = 0; i < 16; i++) {
                x[i] += state[i];
            }
            state[12]++;
            cursor = 0;
        }

        int below(int bound) {
            int limit = 65536 - (65536 % bound);
            for (;;) {
                if (cursor == 32) refill();
                int i = cursor++;
                int r = (block[i >>> 1] >>> (16 * (i & 1))) & 0xFFFF;
                if (r < limit) return r % bound;
            }
        }
    }

    public static boolean check(String password, byte[] header) {
        if (password == null || password.isEmpty() || header == null || header.length != 5) {
            return false;
        }
        int expected = (header[3] & 0xFF) | ((header[4] & 0xFF) << 8);
        return new Stream(password, header).tag == expected;
    }

    public static byte[] inverseMap(String password, int nonce, boolean fine) {
        byte[] header = new byte[]{
                (byte) (((nonce >>> 16) & 127) | (fine ? 128 : 0)),
                (byte) (nonce >>> 8),
                (byte) nonce,
                0,
                0
        };
        Stream rng = new Stream(password, header);
        int cols = fine ? 80 : 40;
        int rows = fine ? 44 : 22;
        int count = cols * rows;
        int[] order = new int[count];
        for (int i = 0; i < count; i++) order[i] = i;
        for (int i = count; i > 1; i--) {
            int j = rng.below(i);
            int tmp = order[i - 1];
            order[i - 1] = order[j];
            order[j] = tmp;
        }
        byte[] inverse = new byte[4 * count];
        for (int pos = 0; pos < count; pos++) {
            int src = order[pos];
            int mode = rng.below(96);
            int srcOffset = 4 * src;
            inverse[srcOffset] = (byte) (pos % cols);
            inverse[srcOffset + 1] = (byte) (pos / cols);
            inverse[srcOffset + 2] = (byte) (mode % 8);
            inverse[srcOffset + 3] = (byte) (mode / 8);
        }
        return inverse;
    }
}
