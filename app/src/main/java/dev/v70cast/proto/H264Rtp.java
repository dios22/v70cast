// Derived from CarWithin (https://github.com/xmz28/CarWithin), AGPL-3.0.
package dev.v70cast.proto;

import java.util.ArrayList;
import java.util.List;

/** Ninebot 5" and 7" video: an Annex-B H.264 frame cut into 1380-byte slices behind a 20-byte RTP-like header. */
public final class H264Rtp {
    public static final int CHUNK = 1380, HEADER = 20;
    private int sequence;

    public List<byte[]> packets(byte[] annexB, long timestampMs, boolean key) {
        List<byte[]> out = new ArrayList<>();
        int end = annexB.length, ext = (int) (timestampMs & 0x3ff) | 0x400;
        for (int off = 0; off < end; off += CHUNK) {
            int n = Math.min(CHUNK, end - off);
            boolean last = off + n == end;
            byte[] p = new byte[HEADER + n];
            p[0] = (byte) 0x90;
            p[1] = (byte) (0x20 | (last ? 0x80 : 0));
            p[2] = (byte) (sequence >>> 8);
            p[3] = (byte) sequence++;
            for (int k = 0; k < 4; k++) p[4 + k] = (byte) (timestampMs >>> (24 - k * 8));
            p[15] = 1;
            p[17] = (byte) ((key ? 1 : 2) | (off == 0 ? 0x10 : 0) | (last ? 8 : 0));
            p[18] = (byte) ext;
            p[19] = (byte) (ext >> 8);
            System.arraycopy(annexB, off, p, HEADER, n);
            out.add(p);
        }
        return out;
    }

    public static byte[] heartbeat(int counter) {
        byte[] p = new byte[20];
        p[0] = (byte) 0x85; p[1] = (byte) 0xcc; p[3] = 4; p[16] = 2;
        for (int i = 0; i < 4; i++) p[12 + i] = (byte) (counter >>> (i * 8));
        return p;
    }

    /** The KCP conversation id the 7-inch dash appends to its 24-byte heartbeat reply. */
    public static long conversation(byte[] p) {
        return (p[20] & 255L) | (p[21] & 255L) << 8 | (p[22] & 255L) << 16 | (p[23] & 255L) << 24;
    }

    public static byte[] bye() { return new byte[]{(byte) 0x80, (byte) 0xcb, 0, 0}; }

    /** Whether an Annex-B buffer contains a NAL unit of this type (7 = SPS, 5 = key picture). */
    public static boolean hasNal(byte[] b, int type) {
        for (int i = 0; i + 3 < b.length; i++)
            if (b[i] == 0 && b[i + 1] == 0 && b[i + 2] == 1 && (b[i + 3] & 31) == type) return true;
        return false;
    }
}
