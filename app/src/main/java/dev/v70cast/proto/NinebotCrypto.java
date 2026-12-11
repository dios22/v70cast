// Ported from CarWithin's NinebotBleProtocol.kt (https://github.com/xmz28/CarWithin), AGPL-3.0.
package dev.v70cast.proto;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.function.Consumer;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;

/** Encrypted Bluetooth frames used by Ninebot vehicles. */
public final class NinebotCrypto {
    public static final class Frame {
        public final int src, dst, command, index;
        public final byte[] payload;
        Frame(byte[] b) { src = b[0] & 255; dst = b[1] & 255; command = b[2] & 255; index = b[3] & 255; payload = Arrays.copyOfRange(b, 4, b.length); }
        public boolean isNavigationAck() {
            return src == 0x23 && dst == 0x3e && command == 0x71 && index == 0
                    && (payload.length == 0 || payload.length == 1 && (payload[0] == 0 || payload[0] == 1));
        }
    }
    public static final class StaleSerial extends GeneralSecurityException { }

    /** Reassembles frames from notification fragments. */
    public static final class Assembler {
        private final byte[] buffer = new byte[255];
        private int count;
        public void append(byte[] bytes, Consumer<byte[]> out) {
            for (byte b : bytes) {
                int u = b & 255;
                if (count == 0 && u != 0x5a) continue;
                if (count == 1 && u != 0xa5) { count = u == 0x5a ? 1 : 0; continue; }
                if (count == 2 && u > 242) { count = 0; continue; }
                buffer[count++] = b;
                if (count >= 3 && count == (buffer[2] & 255) + 13) {
                    byte[] wire = Arrays.copyOf(buffer, count);
                    count = 0;
                    out.accept(wire);
                }
            }
        }
    }

    /** Serial length (0 if not advertised) when this manufacturer data is a supported Ninebot vehicle, else -1. */
    public static int advertisement(int company, byte[] d) {
        if (d.length < 2) return -1;
        int end = d.length - 1, sum = 0, version;
        for (int i = 0; i < end; i++) sum += d[i] & 255;
        if ((~sum & 255) != (d[end] & 255)) return -1;
        if (company == 0x424e) {
            int first = d[0] & 255;
            if (end < 2 || (first >= 1 && first <= 15 && end < 4)) return -1;
            version = d[1] & 255;
        } else if (company == 0x434e) {
            if (end < 3) return -1;
            version = d[2] & 255;
        } else if (company == 0x0f1f) version = d[0] & 15;
        else return -1;
        if (version < 2 || version > 3) return -1;
        if (company != 0x0f1f) return 0;
        int off = 1, serial = 0;
        while (off < end) {
            int marker = d[off++] & 255, type = marker >> 5, len = marker & 31;
            if (off + len > end || (type == 0 && len != 2)) return -1;
            if (type >= 1 && type <= 3) { if (len == 0) return -1; serial = len; }
            off += len;
        }
        return serial;
    }

    private static final byte[] CONSTANT = {(byte) 0x97, (byte) 0xcf, (byte) 0xb8, 2, (byte) 0x84, 0x41, 0x43, (byte) 0xde,
            0x56, 0, 0x2b, 0x3b, 0x34, 0x78, 0x0a, 0x5d};
    private final byte[] name;
    private final Cipher aes;
    private byte[] auth = new byte[16];
    private long tx, rx;

    public NinebotCrypto(String deviceName) throws GeneralSecurityException {
        byte[] n = deviceName.getBytes(StandardCharsets.UTF_8);
        name = Arrays.copyOfRange(n, Math.max(0, n.length - 16), n.length);
        aes = Cipher.getInstance("AES/ECB/NoPadding");
        setKey(name, CONSTANT);
    }

    public void startSession(byte[] parameter) throws GeneralSecurityException {
        if (parameter.length != 16) throw new IllegalArgumentException();
        auth = parameter; tx = 1; rx = 1;
        setKey(name, auth);
    }

    public void authenticateWith(byte[] key) throws GeneralSecurityException { setKey(key, auth); }

    private void setKey(byte[] a, byte[] b) throws GeneralSecurityException {
        byte[] digest = MessageDigest.getInstance("SHA-1").digest(concat(Arrays.copyOf(a, 16), Arrays.copyOf(b, 16)));
        aes.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(Arrays.copyOf(digest, 16), "AES"));
    }

    public byte[] encode(int dst, int command, int index, byte[] payload) throws GeneralSecurityException {
        if (payload.length > 242) throw new IllegalArgumentException();
        byte[] header = {0x5a, (byte) 0xa5, (byte) payload.length};
        byte[] body = concat(new byte[]{0x3e, (byte) dst, (byte) command, (byte) index}, payload);
        long previous = Math.max(tx, rx);
        if (previous == 0) {
            int sum = checksum(body);
            return concat(header, maskInitial(body), new byte[]{0, 0, (byte) sum, (byte) (sum >> 8), 0, 0});
        }
        tx = previous + 1;
        byte[] nonce = nonce(tx);
        return concat(header, crypt(body, nonce), tag(header, body, nonce), new byte[]{(byte) (tx >> 8), (byte) tx});
    }

    public Frame decode(byte[] w) throws GeneralSecurityException {
        if (w.length < 13 || w.length != (w[2] & 255) + 13) throw new IllegalArgumentException();
        int end = w.length - 6;
        byte[] header = Arrays.copyOf(w, 3), cipher = Arrays.copyOfRange(w, 3, end), body;
        int low = (w[w.length - 2] & 255) << 8 | (w[w.length - 1] & 255);
        long high = rx & 0xffff0000L;
        if ((low & 0x8000) == 0 && (rx & 0x8000L) != 0) high += 0x10000;
        long serial = high | low;
        if (serial == 0) {
            if (rx != 0 || tx != 0) throw new StaleSerial();
            body = maskInitial(cipher);
            if (checksum(body) != ((w[end + 2] & 255) | (w[end + 3] & 255) << 8)) throw new GeneralSecurityException("checksum");
        } else {
            if (serial <= rx) throw new StaleSerial();
            byte[] nonce = nonce(serial);
            body = crypt(cipher, nonce);
            if (!MessageDigest.isEqual(tag(header, body, nonce), Arrays.copyOfRange(w, end, end + 4))) throw new GeneralSecurityException("tag");
            rx = serial;
        }
        return new Frame(body);
    }

    private byte[] nonce(long serial) {
        byte[] n = new byte[12];
        for (int i = 0; i < 4; i++) n[i] = (byte) (serial >> ((3 - i) * 8));
        System.arraycopy(auth, 0, n, 4, 8);
        return n;
    }

    private byte[] maskInitial(byte[] in) throws GeneralSecurityException {
        byte[] mask = aes.doFinal(CONSTANT), out = in.clone();
        for (int i = 0; i < out.length; i++) out[i] ^= mask[i % 16];
        return out;
    }

    private byte[] crypt(byte[] in, byte[] nonce) throws GeneralSecurityException {
        byte[] out = in.clone();
        for (int start = 0; start < out.length; start += 16) {
            byte[] mask = aes.doFinal(concat(new byte[]{1}, nonce, new byte[]{0, 0, (byte) (start / 16 + 1)}));
            for (int i = 0; i < Math.min(16, out.length - start); i++) out[start + i] ^= mask[i];
        }
        return out;
    }

    private byte[] tag(byte[] header, byte[] body, byte[] nonce) throws GeneralSecurityException {
        byte[] r = aes.doFinal(concat(new byte[]{0x59}, nonce, new byte[]{0, 0, (byte) body.length}));
        r = aes.doFinal(xor(r, header, 0, header.length));
        for (int start = 0; start < body.length; start += 16) r = aes.doFinal(xor(r, body, start, Math.min(start + 16, body.length)));
        byte[] mask = aes.doFinal(concat(new byte[]{1}, nonce, new byte[]{0, 0, 0}));
        return Arrays.copyOf(xor(r, mask, 0, 16), 4);
    }

    private static byte[] xor(byte[] block, byte[] data, int from, int to) {
        byte[] out = block.clone();
        for (int i = from; i < to; i++) out[i - from] ^= data[i];
        return out;
    }
    private static int checksum(byte[] d) { int s = 0; for (byte b : d) s += b & 255; return ~s & 0xffff; }
    private static byte[] concat(byte[]... parts) {
        int n = 0, at = 0;
        for (byte[] p : parts) n += p.length;
        byte[] out = new byte[n];
        for (byte[] p : parts) { System.arraycopy(p, 0, out, at, p.length); at += p.length; }
        return out;
    }
}
