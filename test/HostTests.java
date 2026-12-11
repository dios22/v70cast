import dev.v70cast.proto.*;
import java.io.*;
import java.net.*;
import java.util.*;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;

/** Runs on the Mac: checks the protocol against captured vectors and streams to a fake dash. */
public class HostTests {
    static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); System.out.println("ok   " + what); }
    static byte[] b(int... v) { byte[] o = new byte[v.length]; for (int i = 0; i < v.length; i++) o[i] = (byte) v[i]; return o; }

    public static void main(String[] a) throws Exception { vectors(); link(); System.out.println("ALL PASSED"); System.exit(0); }

    static void vectors() throws Exception {
        byte[] par = new byte[16], key = new byte[16];
        for (int i = 0; i < 16; i++) { par[i] = (byte) i; key[i] = (byte) (i + 16); }
        NinebotCrypto tx = new NinebotCrypto("test"); tx.startSession(par); tx.authenticateWith(key);
        for (int i = 0; i < 4; i++) tx.encode(0x3a, 0x71, 0, b(1));
        byte[] w = tx.encode(0x3a, 0x71, 0, b(1));
        check(Arrays.equals(w, b(0x5a,0xa5,1,0x71,0xb2,0xff,0x80,0x60,0xe9,0x73,0x12,0x54,0,6)), "BLE encryption matches upstream vector");
        NinebotCrypto rx = new NinebotCrypto("test"); rx.startSession(par); rx.authenticateWith(key);
        List<byte[]> got = new ArrayList<>(); NinebotCrypto.Assembler as = new NinebotCrypto.Assembler();
        as.append(Arrays.copyOf(w, 5), got::add); as.append(Arrays.copyOfRange(w, 5, w.length), got::add);
        check(got.size() == 1 && rx.decode(got.get(0)).command == 0x71, "BLE fragments reassemble and decrypt");
        boolean stale = false; try { rx.decode(w); } catch (NinebotCrypto.StaleSerial e) { stale = true; }
        check(stale, "BLE replay rejected");
        NinebotCrypto p = new NinebotCrypto("NB-1"), q = new NinebotCrypto("NB-1");
        check(q.decode(p.encode(4, 0x5b, 0, new byte[0])).command == 0x5b, "BLE unauthenticated round trip");
        byte[] ad = b(3, 0x22, 0x11, 0x22, 0); int s = 0; for (int i = 0; i < 4; i++) s += ad[i] & 255; ad[4] = (byte) ~s;
        check(NinebotCrypto.advertisement(0x0f1f, ad) == 2 && NinebotCrypto.advertisement(0x1f0f, ad) == -1, "advertisement recognised");
        byte[] jpg = new byte[2805]; new Random(3).nextBytes(jpg); jpg[0]=-1; jpg[1]=(byte)0xd8; jpg[2803]=-1; jpg[2804]=(byte)0xd9;
        List<byte[]> ps = new ArrayList<>(); new JpegRtp(0x6d9c3fc3).sendFrame(jpg, 0xc464f246L, ps::add);
        check(ps.size() == 3 && Arrays.equals(Arrays.copyOf(ps.get(0), 20), b(0x90,0x20,0,0,0xc4,0x64,0xf2,0x46,0x6d,0x9c,0x3f,0xc3,0,0,0,1,0,1,0,0))
            && (ps.get(2)[1] & 255) == 0xa0, "RTP header matches real capture");
        check(Arrays.equals(JpegRtp.heartbeat(0), b(0x85,0xcc,0,3,0,0,0,1,'m','p','v',0,0,0,0,0)), "heartbeat matches real capture");
        check(new JpegRtp(1).bye(9, 0).length == 72, "goodbye packet size");
    }

    /** Fake dash: ignores us for 1.5 s, echoes heartbeats, rebuilds JPEGs, then goes silent. */
    static void link() throws Exception {
        InetAddress lo = InetAddress.getByName("127.0.0.1");
        DatagramSocket dv = new DatagramSocket(0, lo), dc = new DatagramSocket(0, lo);
        int[] good = {0}; boolean[] silent = {false}; boolean[] bye = {false}; List<String> bad = Collections.synchronizedList(new ArrayList<>());
        long t0 = System.currentTimeMillis();
        Thread.ofPlatform().daemon().start(() -> { try { byte[] buf = new byte[2048]; while (true) {
            DatagramPacket d = new DatagramPacket(buf, buf.length); dc.receive(d);
            if ((buf[1] & 255) == 200) { bye[0] = true; continue; }
            if (silent[0] || System.currentTimeMillis() - t0 < 1500) continue;
            byte[] r = b(0x85,0xcc,0,4,0,0,0,1,0,0,0,0,buf[12],buf[13],buf[14],buf[15],2,0,0,0);
            dc.send(new DatagramPacket(r, r.length, d.getSocketAddress())); } } catch (IOException e) { } });
        Thread.ofPlatform().daemon().start(() -> { try { byte[] buf = new byte[2048]; ByteArrayOutputStream f = new ByteArrayOutputStream(); int seq = -1;
            while (true) { DatagramPacket d = new DatagramPacket(buf, buf.length); dv.receive(d);
                int q = (buf[2] & 255) << 8 | buf[3] & 255; if (seq >= 0 && q != ((seq + 1) & 0xffff)) bad.add("sequence gap"); seq = q;
                f.write(buf, 20, d.getLength() - 20);
                if ((buf[1] & 0x80) != 0) { BufferedImage im = ImageIO.read(new ByteArrayInputStream(f.toByteArray())); f.reset();
                    if (im == null || im.getWidth() != 480 || im.getHeight() != 272) bad.add("bad picture"); else good[0]++; } } } catch (IOException e) { } });
        int[] n = {0};
        DashLink.Frames src = () -> { try { BufferedImage im = new BufferedImage(480, 272, BufferedImage.TYPE_INT_RGB);
            Random r = new Random(n[0]++); for (int x = 0; x < 480; x++) for (int y = 0; y < 272; y++) im.setRGB(x, y, r.nextInt(64) | x << 8);
            ByteArrayOutputStream o = new ByteArrayOutputStream(); ImageIO.write(im, "jpg", o); return o.toByteArray(); } catch (IOException e) { return null; } };
        DashLink.Sockets sk = port -> { DatagramSocket s = new DatagramSocket(0, lo); s.connect(lo, port == 5012 ? dv.getLocalPort() : dc.getLocalPort()); return s; };
        DashLink.Listener ls = new DashLink.Listener() { public void log(String m) { System.out.println("     log: " + m); } public void status(String m) { System.out.println("     status: " + m); } };
        DashLink one = new DashLink(sk, src, 10, ls); DashLink.End[] end = new DashLink.End[1];
        Thread t = new Thread(() -> end[0] = one.run()); t.start();
        Thread.sleep(1200); check(good[0] == 0, "no video before the dash answers");
        Thread.sleep(3800); int count = good[0]; check(count >= 20 && count <= 40, "about 10 fps of valid 480x272 pictures (" + count + " in ~3 s)");
        silent[0] = true; t.join(7000); check(end[0] == DashLink.End.LOST, "lost dash detected");
        silent[0] = false; DashLink two = new DashLink(sk, () -> null, 10, ls); Thread u = new Thread(() -> end[0] = two.run()); u.start();
        Thread.sleep(2500); two.stop(); u.join(1000); Thread.sleep(100);
        check(end[0] == DashLink.End.STOPPED && bye[0], "stop sends goodbye");
        check(bad.isEmpty(), "no corrupt frames " + bad);
    }
}
