// Derived from CarWithin (https://github.com/xmz28/CarWithin), AGPL-3.0.
package dev.v70cast.proto;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Ninebot 4.3" video: a complete JPEG cut into 1400-byte slices behind a 20-byte RTP-like header. */
public final class JpegRtp {
    public static final int VIDEO_PORT = 5012, CONTROL_PORT = 5013, CHUNK = 1400, HEADER = 20;
    public interface Sink { void send(byte[] packet) throws IOException; }

    private final int ssrc;
    private int sequence;
    private long packets, octets;

    public JpegRtp(int ssrc) { this.ssrc = ssrc; }

    public void sendFrame(byte[] jpeg, long timestamp, Sink sink) throws IOException {
        int end = jpeg.length;
        if (end < 4 || (jpeg[0] & 255) != 0xff || (jpeg[1] & 255) != 0xd8
                || (jpeg[end - 2] & 255) != 0xff || (jpeg[end - 1] & 255) != 0xd9)
            throw new IllegalArgumentException("not a complete JPEG");
        for (int off = 0; off < end; off += CHUNK) {
            int n = Math.min(CHUNK, end - off);
            byte[] p = new byte[HEADER + n];
            p[0] = (byte) 0x90;
            p[1] = (byte) (0x20 | (off + n == end ? 0x80 : 0)); // marker bit on the last slice
            put16(p, 2, sequence++);
            put32(p, 4, timestamp);
            put32(p, 8, ssrc);
            p[15] = 1;
            p[17] = 1;
            System.arraycopy(jpeg, off, p, HEADER, n);
            sink.send(p);
            packets++;
            octets += n;
        }
    }

    public static byte[] heartbeat(int counter) {
        byte[] p = new byte[16];
        p[0] = (byte) 0x85; p[1] = (byte) 0xcc; p[3] = 3; p[7] = 1;
        p[8] = 'm'; p[9] = 'p'; p[10] = 'v';
        for (int i = 0; i < 4; i++) p[12 + i] = (byte) (counter >>> (i * 8));
        return p;
    }

    /** Counter echoed by the dash, or -1 if this packet is not a heartbeat reply. */
    public static int heartbeatReply(byte[] p, int len) {
        if ((len != 20 && len != 24) || (p[0] & 255) != 0x85 || (p[1] & 255) != 0xcc || p[2] != 0
                || p[3] != (len == 24 ? 5 : 4) || p[4] != 0 || p[5] != 0 || p[6] != 0 || p[7] != 1
                || p[8] != 0 || p[9] != 0 || p[10] != 0 || p[11] != 0
                || p[16] != 2 || p[17] != 0 || p[18] != 0 || p[19] != 0) return -1;
        return (p[12] & 255) | (p[13] & 255) << 8 | (p[14] & 255) << 16 | (p[15] & 255) << 24;
    }

    /** RTCP sender report + BYE, as the official app sends when casting ends. */
    public byte[] bye(long timestamp, long unixMillis) {
        byte[] reason = "jlibrtp says bye bye!".getBytes(StandardCharsets.US_ASCII);
        byte[] p = new byte[72];
        p[0] = (byte) 0x80; p[1] = (byte) 200; p[3] = 6;
        put32(p, 4, ssrc);
        put32(p, 8, unixMillis / 1000 + 2208988800L);
        put32(p, 12, (unixMillis % 1000) * 0x100000000L / 1000);
        put32(p, 16, timestamp);
        put32(p, 20, packets);
        put32(p, 24, octets);
        p[28] = (byte) 0x81; p[29] = (byte) 203; put16(p, 30, 10);
        put32(p, 32, ssrc);
        p[36] = (byte) reason.length;
        System.arraycopy(reason, 0, p, 37, reason.length);
        return p;
    }

    private static void put16(byte[] p, int i, int n) { p[i] = (byte) (n >>> 8); p[i + 1] = (byte) n; }
    private static void put32(byte[] p, int i, long n) { for (int k = 0; k < 4; k++) p[i + k] = (byte) (n >>> (24 - k * 8)); }
}
